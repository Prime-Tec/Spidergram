/*
 * Spidergram: end-to-end encryption for chosen Telegram group chats.
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram;

import org.telegram.SQLite.SQLiteCursor;
import org.telegram.SQLite.SQLiteDatabase;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessageCustomParamsHelper;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.NativeByteBuffer;
import org.telegram.tgnet.TLRPC;

import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import android.text.TextUtils;

/**
 * The history of a chat that has messages known to this phone only (backup channel): a jump to a message and
 * scrolling on from there, see {@link SpiderPlaces}. In all other chats {@link #of} gives null after one look into
 * an index, and the app's own queries run.
 */
public final class SpiderHistory {

    /** At most so many of the backup channel are added to one page from Telegram's servers. */
    private static final int MAX_BESIDE = 200;
    private static final long WAIT_MS = 5_000;

    private final SpiderPlaces places;

    /** The wanted message if it is one of the backup channel, else 0. */
    public int target;
    /** Telegram's last message before it. */
    public int near;
    private boolean onlyMine;

    private SpiderHistory(SpiderPlaces places) {
        this.places = places;
    }

    private static SpiderPlaces places(SQLiteDatabase database, long dialogId, long topicId) {
        return new SpiderPlaces((sql, columns) -> {
            ArrayList<int[]> out = new ArrayList<>();
            SQLiteCursor cursor = database.queryFinalized(sql);
            try {
                while (cursor.next()) {
                    int[] row = new int[columns];
                    for (int i = 0; i < columns; i++) {
                        row[i] = cursor.intValue(i);
                    }
                    out.add(row);
                }
            } finally {
                cursor.dispose();
            }
            return out;
        }, dialogId, topicId);
    }

    /** MessagesStorage, storage queue; null if the app does everything itself. */
    public static SpiderHistory of(SQLiteDatabase database, long dialogId, long topicId, int mode) throws Exception {
        if (mode != 0 || DialogObject.isEncryptedDialog(dialogId)) {
            return null;
        }
        SpiderPlaces places = places(database, dialogId, topicId);
        return places.any() ? new SpiderHistory(places) : null;
    }

    /** A jump to this message is asked for; true if it is one of the backup channel and here. */
    public boolean to(int id) throws Exception {
        int date = id < 0 ? places.dateOf(id) : -1;
        if (date == -1) {
            return false;
        }
        target = id;
        near = places.telegramBefore(date);
        return true;
    }

    /**
     * The app scrolls on from this id of Telegram's. After a jump into a long talk over the backup channel it has none:
     * then the one at this date, for the holes in the history and for the servers too.
     */
    public int edge(int loadType, int id, int date) throws Exception {
        if (date != 0 && (loadType == MessagesController.LOAD_FORWARD && id <= 0 || loadType == MessagesController.LOAD_BACKWARD && id == Integer.MAX_VALUE)) {
            onlyMine = true;
            return places.edge(loadType == MessagesController.LOAD_FORWARD, date);
        }
        return id;
    }

    /** The last message of the chat: where scrolling down ends. */
    public int last() throws Exception {
        return places.last();
    }

    /** The rest of the query for the messages around a place, null if there are none. */
    public String around(int x, int holeMin, int holeMax, int count) throws Exception {
        return in(places.around(target, x, holeMin, holeMax, count / 2));
    }

    /** The same for the messages after those that are shown. */
    public String after(int x, int date, int holeMax, int count) throws Exception {
        return in(places.after(x, !onlyMine && x > 0, date, holeMax, count));
    }

    private static String in(ArrayList<Integer> ids) {
        return ids.isEmpty() ? null : " AND m.mid IN (" + TextUtils.join(",", ids) + ")";
    }

    /** Newest first; false if the app should do it (none of the backup channel among them, or messages of bots with a place of their own). */
    public static boolean sort(ArrayList<TLRPC.Message> messages) {
        int[] ids = new int[messages.size()];
        int[] dates = new int[ids.length];
        boolean mine = false;
        for (int i = 0; i < ids.length; i++) {
            TLRPC.Message m = messages.get(i);
            if (MessageObject.isEphemeralMessageId(m.id)) {
                return false;
            }
            ids[i] = m.id;
            dates[i] = m.date;
            mine |= m.id < 0;
        }
        if (!mine) {
            return false;
        }
        ArrayList<TLRPC.Message> sorted = new ArrayList<>(ids.length);
        for (int i : SpiderPlaces.order(ids, dates)) {
            sorted.add(messages.get(i));
        }
        messages.clear();
        messages.addAll(sorted);
        return true;
    }

    /**
     * MessagesController, network thread: a page came from Telegram's servers, which do not know the messages of the
     * backup channel. Those that belong between its messages; empty in chats without encryption.
     */
    public static ArrayList<TLRPC.Message> beside(int account, long dialogId, long topicId, int loadType, int maxId, int count, ArrayList<TLRPC.Message> page) {
        ArrayList<TLRPC.Message> out = new ArrayList<>();
        if (loadType == MessagesController.LOAD_BACKWARD || !SpiderKeys.hasAny() || !SpiderKeys.hasKeys(account, dialogId)) {
            return out; // back in time the phone's own pages have all of them already
        }
        int since = Integer.MAX_VALUE;
        int until = 0;
        for (TLRPC.Message m : page) {
            if (m.id > 0 && m.date > 0) {
                since = Math.min(since, m.date);
                until = Math.max(until, m.date);
            }
        }
        final boolean forward = loadType == MessagesController.LOAD_FORWARD;
        if (forward && page.size() != count) {
            until = Integer.MAX_VALUE; // Telegram has nothing further
        } else if (page.isEmpty()) {
            return out;
        }
        final int from = since;
        final int to = until;
        final MessagesStorage storage = MessagesStorage.getInstance(account);
        final CountDownLatch done = new CountDownLatch(1);
        storage.getStorageQueue().postRunnable(() -> {
            ArrayList<TLRPC.Message> found = new ArrayList<>();
            try {
                SpiderPlaces places = places(storage.getDatabase(), dialogId, topicId);
                if (places.any()) {
                    int shown = forward ? places.dateOf(maxId) : -1;
                    ArrayList<Integer> ids = places.between(shown != -1 ? Math.min(shown, from) : from, to, MAX_BESIDE);
                    if (!ids.isEmpty()) {
                        read(account, storage, dialogId, topicId, ids, found);
                    }
                }
            } catch (Throwable e) {
                FileLog.e(e);
            }
            synchronized (out) {
                out.addAll(found);
            }
            done.countDown();
        });
        try {
            done.await(WAIT_MS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ignore) {
        }
        synchronized (out) {
            return new ArrayList<>(out);
        }
    }

    private static void read(int account, MessagesStorage storage, long dialogId, long topicId, ArrayList<Integer> ids, ArrayList<TLRPC.Message> out) throws Exception {
        final long me = UserConfig.getInstance(account).getClientUserId();
        final MessagesController controller = MessagesController.getInstance(account);
        SQLiteCursor cursor = storage.getDatabase().queryFinalized("SELECT m.data, m.mid, m.date, m.read_state, m.send_state, m.mention, m.replydata, m.custom_params FROM "
                + (topicId != 0 ? "messages_topics" : "messages_v2") + " as m WHERE m.uid = " + dialogId + (topicId != 0 ? " AND m.topic_id = " + topicId : "") + in(ids));
        try {
            while (cursor.next()) {
                NativeByteBuffer data = cursor.byteBufferValue(0);
                if (data == null) {
                    continue;
                }
                TLRPC.Message m = TLRPC.Message.TLdeserialize(data, data.readInt32(false), false);
                if (m != null) {
                    m.send_state = cursor.intValue(4); // readAttachPath looks at it
                    m.id = cursor.intValue(1);
                    m.readAttachPath(data, me);
                }
                data.reuse();
                if (m == null) {
                    continue;
                }
                m.date = cursor.intValue(2);
                m.dialog_id = dialogId;
                MessageObject.setUnreadFlags(m, cursor.intValue(3));
                m.mentioned = cursor.intValue(5) != 0;
                if (m.reply_to != null && !cursor.isNull(6)) {
                    NativeByteBuffer reply = cursor.byteBufferValue(6);
                    if (reply != null) {
                        if (m.reply_to.reply_to_msg_id != 0) {
                            m.replyMessage = TLRPC.Message.TLdeserialize(reply, reply.readInt32(false), false);
                            if (m.replyMessage != null) {
                                m.replyMessage.readAttachPath(reply, me);
                            }
                        }
                        reply.reuse();
                    }
                }
                NativeByteBuffer params = cursor.byteBufferValue(7);
                if (params != null) {
                    MessageCustomParamsHelper.readLocalParams(m, params);
                    params.reuse();
                }
                out.add(m);
            }
        } finally {
            cursor.dispose();
        }
        for (TLRPC.Message m : out) {
            long author = m.from_id == null ? 0 : MessageObject.getPeerId(m.from_id);
            if (author > 0 && controller.getUser(author) == null) {
                TLRPC.User user = storage.getUser(author);
                if (user != null) {
                    AndroidUtilities.runOnUIThread(() -> controller.putUser(user, true));
                }
            }
        }
    }
}
