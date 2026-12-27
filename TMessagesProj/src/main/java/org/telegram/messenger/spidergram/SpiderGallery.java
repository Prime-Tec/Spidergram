/*
 * Spidergram: end-to-end encryption for chosen Telegram group chats.
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram;

import org.telegram.SQLite.SQLiteCursor;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MediaDataController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.NativeByteBuffer;
import org.telegram.tgnet.RequestDelegate;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.Vector;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;

/**
 * The tabs of a chat with encryption: photos and videos, files, voice messages, links, music, GIFs, polls. For
 * Telegram's servers every encrypted attachment is a nameless file, every encrypted text is gibberish, and
 * messages of the backup channel do not exist. So what the servers answer is completed here with what this
 * phone has, and a nameless file stays under «Files» only if it is one.
 *
 * How the app keeps and pages its lists stays as it is. For that the last message of a page is one that the
 * servers know (the next page is asked for from there) unless the page is the last one.
 */
public final class SpiderGallery {

    private static final int STEP = 100;
    /** How many times the servers are asked on for one page of «Files» while nothing but other encrypted things comes. */
    private static final int MAX_STEPS = 15;
    private static final int FEW_STEPS = 3;
    private static final long WAIT_MS = 10_000;
    private static final int MANY = 3000;

    private SpiderGallery() {
    }

    /** A page of a list as the app gets it; end: there is nothing further; alone: the servers were not asked. */
    private static final class Page extends TLRPC.TL_messages_messagesSlice {
        boolean end;
        boolean alone;
    }

    private static final class Plain extends TLRPC.TL_messages_search {
    }

    private static final class PlainCounters extends TLRPC.TL_messages_getSearchCounters {
    }

    private static final class PlainPositions extends TLRPC.TL_messages_getSearchResultsPositions {
    }

    // ---- what the app asks ------------------------------------------------------------------------------

    /** MediaDataController: lists by photos or videos alone are not in the app's own cache with everything. */
    public static boolean skipsCache(int account, long dialogId, int type) {
        return (type == MediaDataController.MEDIA_PHOTOS_ONLY || type == MediaDataController.MEDIA_VIDEOS_ONLY) && SpiderKeys.hasKeys(account, dialogId);
    }

    /** MediaDataController: whether a list ends with this answer (Telegram says so with an empty page only). */
    public static boolean isEnd(TLObject response) {
        return response instanceof Page && ((Page) response).end;
    }

    /**
     * MediaDataController: what of a page goes into its cache, null if it is to know nothing of it. Messages of the
     * backup channel have their place there already, and what this phone has says nothing about what the servers have.
     */
    public static ArrayList<TLRPC.Message> forCache(TLObject response, ArrayList<TLRPC.Message> messages, int minId) {
        if (!(response instanceof Page)) {
            return messages;
        }
        if (((Page) response).alone) {
            return null;
        }
        ArrayList<TLRPC.Message> out = new ArrayList<>();
        for (TLRPC.Message m : messages) {
            if (m.id > 0) {
                out.add(m);
            }
        }
        return out.isEmpty() && minId != 0 ? null : out;
    }

    /** Network thread; true if the answer will come from here. */
    static boolean answer(int account, TLObject request, RequestDelegate done) {
        if (request.getClass() == TLRPC.TL_messages_search.class) {
            TLRPC.TL_messages_search r = (TLRPC.TL_messages_search) request;
            long dialogId = DialogObject.getPeerDialogId(r.peer);
            if (typeOf(r.filter) == -1 || r.q != null && !r.q.trim().isEmpty() || r.from_id != null || r.saved_peer_id != null
                    || r.saved_reaction != null && !r.saved_reaction.isEmpty() || dialogId == 0 || !SpiderKeys.hasKeys(account, dialogId)) {
                return false;
            }
            new Load(account, dialogId, r, done).start();
            return true;
        } else if (request.getClass() == TLRPC.TL_messages_getSearchCounters.class) {
            TLRPC.TL_messages_getSearchCounters r = (TLRPC.TL_messages_getSearchCounters) request;
            long dialogId = DialogObject.getPeerDialogId(r.peer);
            if (r.saved_peer_id != null || dialogId == 0 || !SpiderKeys.hasKeys(account, dialogId)) {
                return false;
            }
            counters(account, dialogId, r, done);
            return true;
        } else if (request.getClass() == TLRPC.TL_messages_getSearchResultsPositions.class) {
            TLRPC.TL_messages_getSearchResultsPositions r = (TLRPC.TL_messages_getSearchResultsPositions) request;
            long dialogId = DialogObject.getPeerDialogId(r.peer);
            if (r.saved_peer_id != null || dialogId == 0 || !SpiderKeys.hasKeys(account, dialogId)) {
                return false;
            }
            positions(account, dialogId, r, done);
            return true;
        }
        return false;
    }

    // ---- kinds ------------------------------------------------------------------------------------------

    static int typeOf(TLRPC.MessagesFilter f) {
        if (f instanceof TLRPC.TL_inputMessagesFilterPhotoVideo) {
            return MediaDataController.MEDIA_PHOTOVIDEO;
        } else if (f instanceof TLRPC.TL_inputMessagesFilterPhotos) {
            return MediaDataController.MEDIA_PHOTOS_ONLY;
        } else if (f instanceof TLRPC.TL_inputMessagesFilterVideo) {
            return MediaDataController.MEDIA_VIDEOS_ONLY;
        } else if (f instanceof TLRPC.TL_inputMessagesFilterDocument) {
            return MediaDataController.MEDIA_FILE;
        } else if (f instanceof TLRPC.TL_inputMessagesFilterRoundVoice) {
            return MediaDataController.MEDIA_AUDIO;
        } else if (f instanceof TLRPC.TL_inputMessagesFilterUrl) {
            return MediaDataController.MEDIA_URL;
        } else if (f instanceof TLRPC.TL_inputMessagesFilterMusic) {
            return MediaDataController.MEDIA_MUSIC;
        } else if (f instanceof TLRPC.TL_inputMessagesFilterGif) {
            return MediaDataController.MEDIA_GIF;
        } else if (f instanceof TLRPC.TL_inputMessagesFilterPoll) {
            return MediaDataController.MEDIA_POLL;
        }
        return -1;
    }

    /** Photos and videos are kept together. */
    private static int rowType(int type) {
        return type == MediaDataController.MEDIA_PHOTOS_ONLY || type == MediaDataController.MEDIA_VIDEOS_ONLY ? MediaDataController.MEDIA_PHOTOVIDEO : type;
    }

    static boolean fits(TLRPC.Message m, int type) {
        if (!MediaDataController.canAddMessageToMedia(m)) {
            return false;
        }
        int t = MediaDataController.getMediaType(m);
        if (type == MediaDataController.MEDIA_PHOTOS_ONLY || type == MediaDataController.MEDIA_VIDEOS_ONLY) {
            return t == MediaDataController.MEDIA_PHOTOVIDEO && m.media instanceof TLRPC.TL_messageMediaPhoto == (type == MediaDataController.MEDIA_PHOTOS_ONLY);
        }
        return t == type;
    }

    private static boolean isEncrypted(int account, long dialogId, int id) {
        return id < 0 || SpiderMarks.isEncrypted(account, dialogId, id);
    }

    private static void sort(ArrayList<TLRPC.Message> messages) {
        Collections.sort(messages, (a, b) -> SpiderRelay.newerFirst(a.date, a.id, b.date, b.id));
    }

    // ---- this phone's database (storage queue) ------------------------------------------------------------

    private static String table(long topicId) {
        return topicId != 0 ? "media_topics" : "media_v4";
    }

    private static String place(long dialogId, long topicId) {
        return "uid = " + dialogId + (topicId != 0 ? " AND topic_id = " + topicId : "");
    }

    private static TLRPC.Message read(int account, long dialogId, SQLiteCursor cursor) throws Exception {
        NativeByteBuffer data = cursor.byteBufferValue(0);
        if (data == null) {
            return null;
        }
        TLRPC.Message m = TLRPC.Message.TLdeserialize(data, data.readInt32(false), false);
        if (m != null) {
            m.readAttachPath(data, UserConfig.getInstance(account).getClientUserId());
            m.id = cursor.intValue(1);
            m.dialog_id = dialogId;
        }
        data.reuse();
        return m;
    }

    private static int one(int account, String sql, int otherwise) {
        SQLiteCursor cursor = null;
        try {
            cursor = MessagesStorage.getInstance(account).getDatabase().queryFinalized(sql);
            return cursor.next() ? cursor.intValue(0) : otherwise;
        } catch (Throwable e) {
            FileLog.e(e);
            return otherwise;
        } finally {
            if (cursor != null) {
                cursor.dispose();
            }
        }
    }

    private static int dateOf(int account, long dialogId, int id, int otherwise) {
        int date = one(account, "SELECT date FROM messages_v2 WHERE uid = " + dialogId + " AND mid = " + id, -1);
        return date != -1 ? date : one(account, "SELECT date FROM media_v4 WHERE uid = " + dialogId + " AND mid = " + id + " LIMIT 1", otherwise);
    }

    /** The encrypted messages of a kind on this phone that match, in this order, at most max. */
    private static ArrayList<TLRPC.Message> local(int account, long dialogId, long topicId, int type, String where, String order, int max, boolean encryptedOnly) {
        ArrayList<TLRPC.Message> out = new ArrayList<>();
        SQLiteCursor cursor = null;
        try {
            cursor = MessagesStorage.getInstance(account).getDatabase().queryFinalized("SELECT data, mid FROM " + table(topicId) + " WHERE " + place(dialogId, topicId)
                    + " AND type = " + rowType(type) + where + " ORDER BY date " + order + ", mid " + order);
            while (out.size() < max && cursor.next()) {
                if (encryptedOnly && !isEncrypted(account, dialogId, cursor.intValue(1))) {
                    continue;
                }
                TLRPC.Message m = read(account, dialogId, cursor);
                if (m != null && fits(m, type)) {
                    out.add(m);
                }
            }
        } catch (Throwable e) {
            FileLog.e(e);
        } finally {
            if (cursor != null) {
                cursor.dispose();
            }
        }
        return out;
    }

    /**
     * MediaDataController, storage queue: a page from the app's own cache. Encrypted messages that are on
     * Telegram are in it already, those of the backup channel are added.
     */
    public static void complete(int account, TLRPC.messages_Messages res, long dialogId, long topicId, int type, int maxId, int minId, boolean end) {
        if (!SpiderKeys.hasAny() || !SpiderKeys.hasKeys(account, dialogId)) {
            return;
        }
        try {
            if (type == MediaDataController.MEDIA_FILE) {
                // Earlier versions kept every encrypted attachment that the servers named here.
                for (int i = res.messages.size() - 1; i >= 0; i--) {
                    if (!fits(res.messages.get(i), type)) {
                        res.messages.remove(i);
                    }
                }
            }
            if (res.messages.isEmpty() && !end || minId != 0 && res.messages.size() <= 1) {
                return; // the app asks the servers now, and their answer is completed
            }
            String from;
            if (minId != 0) {
                from = " AND date >= " + dateOf(account, dialogId, minId, 0) + " AND date <= " + res.messages.get(0).date;
            } else {
                from = (maxId == 0 || maxId == Integer.MAX_VALUE ? "" : " AND date <= " + dateOf(account, dialogId, maxId, Integer.MAX_VALUE))
                        + (end || res.messages.isEmpty() ? "" : " AND date >= " + res.messages.get(res.messages.size() - 1).date);
            }
            ArrayList<TLRPC.Message> mine = local(account, dialogId, topicId, type, " AND mid < 0" + from, "DESC", 300, true);
            if (!mine.isEmpty()) {
                res.messages.addAll(mine);
                sort(res.messages);
                SpiderSearch.people(account, res, new ArrayList<>(), new ArrayList<>());
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    // ---- a page from the servers ------------------------------------------------------------------------------

    private static final class Load {
        private final int account;
        private final long dialogId;
        private final int type;
        private final TLRPC.TL_messages_search r;
        private final RequestDelegate done;
        private final MessagesStorage storage;
        private final int limit;
        private final ArrayList<TLRPC.Message> found = new ArrayList<>();
        private final ArrayList<TLRPC.User> users = new ArrayList<>();
        private final ArrayList<TLRPC.Chat> chats = new ArrayList<>();
        /** Where the page begins: a message that the servers know, and the date of the message that was named. */
        private int offsetId;
        private int offsetDate = Integer.MAX_VALUE;
        private int total;
        private int steps;
        private boolean over;

        Load(int account, long dialogId, TLRPC.TL_messages_search r, RequestDelegate done) {
            this.account = account;
            this.dialogId = dialogId;
            this.type = typeOf(r.filter);
            this.r = r;
            this.done = done;
            this.storage = MessagesStorage.getInstance(account);
            this.limit = r.limit <= 0 ? 50 : r.limit;
        }

        /** Everything here runs on the storage queue. */
        void start() {
            storage.getStorageQueue().postRunnable(() -> {
                offsetId = r.offset_id == Integer.MAX_VALUE ? 0 : r.offset_id;
                if (offsetId != 0) {
                    offsetDate = dateOf(account, dialogId, offsetId, Integer.MAX_VALUE);
                }
                if (offsetId < 0) {
                    // The servers do not know it: the nearest older message they know stands for it.
                    int near = one(account, "SELECT mid FROM messages_v2 WHERE uid = " + dialogId + " AND mid > 0 AND date <= " + offsetDate + " ORDER BY date DESC, mid DESC LIMIT 1", 0);
                    offsetId = r.add_offset < 0 ? Math.max(1, near) : near + 1;
                }
                storage.getStorageQueue().postRunnable(() -> finish(false, true), WAIT_MS);
                next(offsetId, r.add_offset, limit);
            });
        }

        private void next(int from, int add, int limit) {
            if (SpiderRelay.telegramDown(account)) {
                finish(false, true);
                return;
            }
            Plain p = new Plain();
            p.peer = r.peer;
            p.q = "";
            p.top_msg_id = r.top_msg_id;
            p.flags = r.flags;
            p.filter = r.filter;
            p.min_date = r.min_date;
            p.max_date = r.max_date;
            p.offset_id = from;
            p.add_offset = add;
            p.limit = limit;
            ConnectionsManager.getInstance(account).sendRequest(p, (response, error) -> storage.getStorageQueue().postRunnable(() -> {
                if (over) {
                    return;
                }
                if (!(response instanceof TLRPC.messages_Messages)) {
                    finish(false, true);
                    return;
                }
                TLRPC.messages_Messages res = (TLRPC.messages_Messages) response;
                users.addAll(res.users);
                chats.addAll(res.chats);
                total = Math.max(total, res.count);
                int last = 0;
                for (TLRPC.Message m : res.messages) {
                    if (m instanceof TLRPC.TL_messageEmpty) {
                        continue;
                    }
                    last = m.id;
                    m.dialog_id = dialogId;
                    if (type != MediaDataController.MEDIA_FILE || fits(m, type)) {
                        found.add(m);
                    }
                }
                boolean end = last == 0 || res.getClass() == TLRPC.TL_messages_messages.class;
                steps++;
                if (r.add_offset < 0 || end || type != MediaDataController.MEDIA_FILE || found.size() >= Math.max(1, this.limit / 2) || !found.isEmpty() && steps >= FEW_STEPS) {
                    finish(end, false);
                } else if (steps >= MAX_STEPS) {
                    finish(true, false);
                } else {
                    next(last, 0, STEP);
                }
            }), ConnectionsManager.RequestFlagFailOnServerErrors);
        }

        /** end: the servers have nothing further; alone: without them. */
        private void finish(boolean end, boolean alone) {
            if (over) {
                return;
            }
            over = true;
            Page out = new Page();
            out.alone = alone;
            try {
                if (r.add_offset < 0) {
                    newer(out, alone);
                } else {
                    older(out, end || alone, alone);
                }
                SpiderSearch.people(account, out, users, chats);
                out.count = total + uncounted(account, dialogId, r.top_msg_id, alone)[type];
            } catch (Throwable e) {
                FileLog.e(e);
            }
            out.count = Math.max(out.count, out.messages.size());
            Utilities.stageQueue.postRunnable(() -> done.run(out, null));
        }

        private ArrayList<TLRPC.Message> union(ArrayList<TLRPC.Message> mine) {
            HashSet<Integer> ids = new HashSet<>();
            ArrayList<TLRPC.Message> all = new ArrayList<>();
            for (TLRPC.Message m : found) {
                if (ids.add(m.id)) {
                    all.add(m);
                }
            }
            for (TLRPC.Message m : mine) {
                if (ids.add(m.id)) {
                    all.add(m);
                }
            }
            sort(all);
            return all;
        }

        /** The list as far as this phone and the servers' page go, newest first. */
        private ArrayList<TLRPC.Message> with(String where, String order, int max, boolean alone, boolean[] more) {
            ArrayList<TLRPC.Message> mine = local(account, dialogId, r.top_msg_id, type, where, order, max + 1, !alone);
            more[0] = mine.size() > max;
            return union(mine);
        }

        private void older(Page out, boolean end, boolean alone) {
            String where = offsetId == 0 ? "" : " AND (mid > 0 AND mid < " + offsetId + " OR mid < 0 AND date <= " + offsetDate + ")";
            if (!end) {
                TLRPC.Message last = found.get(found.size() - 1);
                where += " AND (mid > " + last.id + " OR mid < 0 AND date >= " + last.date + ")";
            }
            boolean[] more = new boolean[1];
            ArrayList<TLRPC.Message> all = with(where, "DESC", limit, alone, more);
            int n = all.size();
            if (n > limit) {
                // Up to a message that the servers know: the next page begins there.
                n = limit;
                while (n > 0 && all.get(n - 1).id < 0) {
                    n--;
                }
                if (n == 0) {
                    all = with(where, "DESC", MANY, alone, more);
                    n = limit;
                    while (n < all.size() && all.get(n - 1).id < 0) {
                        n++;
                    }
                }
            }
            out.messages.addAll(all.subList(0, n));
            out.end = end && !more[0] && n == all.size();
        }

        private void newer(Page out, boolean alone) {
            boolean full = !alone && found.size() >= limit;
            String where = " AND (mid > " + offsetId + " OR mid < 0 AND date >= " + offsetDate + ")";
            if (full) {
                where += " AND (mid > 0 AND mid < " + found.get(0).id + " OR mid < 0 AND date <= " + found.get(0).date + ")";
            }
            boolean[] more = new boolean[1];
            ArrayList<TLRPC.Message> all = with(where, "ASC", limit, alone, more);
            int from = Math.max(0, all.size() - limit);
            while (from > 0 && all.get(from).id < 0) {
                from--;
            }
            if (from == 0 && more[0]) {
                all = with(where, "ASC", MANY, alone, more);
                from = Math.max(0, all.size() - limit);
                while (from > 0 && all.get(from).id < 0) {
                    from--;
                }
            }
            out.messages.addAll(all.subList(from, all.size()));
            out.end = from == 0 && !full && !more[0];
        }
    }

    // ---- numbers ------------------------------------------------------------------------------------------------

    /** How many messages of each kind the servers do not count as such; all that this phone has if it is asked alone. */
    private static int[] uncounted(int account, long dialogId, long topicId, boolean alone) {
        int[] n = new int[MediaDataController.MEDIA_TYPES_COUNT];
        SQLiteCursor cursor = null;
        try {
            cursor = MessagesStorage.getInstance(account).getDatabase().queryFinalized("SELECT data, mid, type FROM " + table(topicId) + " WHERE " + place(dialogId, topicId));
            while (cursor.next()) {
                int id = cursor.intValue(1);
                int type = cursor.intValue(2);
                if (type < 0 || type > MediaDataController.MEDIA_GIF && type != MediaDataController.MEDIA_POLL || !alone && !isEncrypted(account, dialogId, id)) {
                    continue;
                }
                if (type == MediaDataController.MEDIA_FILE) {
                    if (alone || id < 0) {
                        n[type]++; // the others are on the servers, as files
                    }
                    continue;
                }
                n[type]++;
                if (!alone && id > 0 && type != MediaDataController.MEDIA_URL && type != MediaDataController.MEDIA_POLL) {
                    n[MediaDataController.MEDIA_FILE]--;
                }
                if (type == MediaDataController.MEDIA_PHOTOVIDEO) {
                    TLRPC.Message m = read(account, dialogId, cursor);
                    n[m != null && m.media instanceof TLRPC.TL_messageMediaPhoto ? MediaDataController.MEDIA_PHOTOS_ONLY : MediaDataController.MEDIA_VIDEOS_ONLY]++;
                }
            }
        } catch (Throwable e) {
            FileLog.e(e);
        } finally {
            if (cursor != null) {
                cursor.dispose();
            }
        }
        return n;
    }

    private static void counters(int account, long dialogId, TLRPC.TL_messages_getSearchCounters r, RequestDelegate done) {
        MessagesStorage storage = MessagesStorage.getInstance(account);
        boolean[] over = new boolean[1];
        RequestDelegate finish = (response, error) -> storage.getStorageQueue().postRunnable(() -> {
            if (over[0]) {
                return;
            }
            over[0] = true;
            boolean alone = !(response instanceof Vector);
            int[] mine = uncounted(account, dialogId, r.top_msg_id, alone);
            Vector<TLRPC.TL_messages_searchCounter> out = new Vector<>(TLRPC.TL_messages_searchCounter::TLdeserialize);
            for (TLRPC.MessagesFilter f : r.filters) {
                TLRPC.TL_messages_searchCounter c = new TLRPC.TL_messages_searchCounter();
                c.filter = f;
                if (!alone) {
                    for (Object o : ((Vector<?>) response).objects) {
                        if (o instanceof TLRPC.TL_messages_searchCounter && ((TLRPC.TL_messages_searchCounter) o).filter.getClass() == f.getClass()) {
                            c.count = ((TLRPC.TL_messages_searchCounter) o).count;
                        }
                    }
                }
                int type = typeOf(f);
                if (type != -1) {
                    c.count = Math.max(0, c.count + mine[type]);
                }
                out.objects.add(c);
            }
            Utilities.stageQueue.postRunnable(() -> {
                done.run(out, null);
                if (alone) {
                    // The app keeps these numbers; they are to be asked for again.
                    storage.getStorageQueue().postRunnable(() -> {
                        try {
                            storage.getDatabase().executeFast("UPDATE " + (r.top_msg_id != 0 ? "media_counts_topics" : "media_counts_v2") + " SET old = 1 WHERE " + place(dialogId, r.top_msg_id)).stepThis().dispose();
                        } catch (Throwable e) {
                            FileLog.e(e);
                        }
                    }, 1000);
                }
            });
        });
        if (SpiderRelay.telegramDown(account)) {
            finish.run(null, null);
            return;
        }
        PlainCounters p = new PlainCounters();
        p.flags = r.flags;
        p.peer = r.peer;
        p.top_msg_id = r.top_msg_id;
        p.filters = r.filters;
        ConnectionsManager.getInstance(account).sendRequest(p, finish, ConnectionsManager.RequestFlagFailOnServerErrors);
        Utilities.stageQueue.postRunnable(() -> finish.run(null, null), WAIT_MS);
    }

    private static final String PREF_RECOUNTED = "galleryRecounted";

    /** Once after the update: earlier versions kept the servers' numbers, the app is to ask for them again. */
    static void recountOnce() {
        try {
            if (SpiderKeys.prefs().getBoolean(PREF_RECOUNTED, false)) {
                return;
            }
            SpiderKeys.prefs().edit().putBoolean(PREF_RECOUNTED, true).apply();
            for (SpiderKeys.ChatRef ref : SpiderKeys.allEncryptedDialogs()) {
                SpiderAuto.Self self = SpiderAuto.self(ref.ownerUid, ref.dialogId);
                if (self == null) {
                    continue;
                }
                final long dialogId = ref.dialogId;
                MessagesStorage storage = MessagesStorage.getInstance(self.account);
                storage.getStorageQueue().postRunnable(() -> {
                    try {
                        storage.getDatabase().executeFast("UPDATE media_counts_v2 SET old = 1 WHERE uid = " + dialogId).stepThis().dispose();
                        storage.getDatabase().executeFast("UPDATE media_counts_topics SET old = 1 WHERE uid = " + dialogId).stepThis().dispose();
                    } catch (Throwable e) {
                        FileLog.e(e);
                    }
                });
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    /** The marks of the fast scroll: places in the servers' list, which is shorter than the one shown. */
    private static void positions(int account, long dialogId, TLRPC.TL_messages_getSearchResultsPositions r, RequestDelegate done) {
        int type = typeOf(r.filter);
        if (type == -1 || type == MediaDataController.MEDIA_FILE || SpiderRelay.telegramDown(account)) {
            TLRPC.TL_error e = new TLRPC.TL_error();
            e.code = 400;
            e.text = "SPIDERGRAM_NO_POSITIONS";
            Utilities.stageQueue.postRunnable(() -> done.run(null, e)); // the list scrolls without them
            return;
        }
        PlainPositions p = new PlainPositions();
        p.flags = r.flags;
        p.peer = r.peer;
        p.filter = r.filter;
        p.offset_id = r.offset_id;
        p.limit = r.limit;
        ConnectionsManager.getInstance(account).sendRequest(p, (response, error) -> {
            if (!(response instanceof TLRPC.TL_messages_searchResultsPositions)) {
                done.run(response, error);
                return;
            }
            MessagesStorage.getInstance(account).getStorageQueue().postRunnable(() -> {
                int mine = uncounted(account, dialogId, 0, false)[type];
                TLRPC.TL_messages_searchResultsPositions res = (TLRPC.TL_messages_searchResultsPositions) response;
                res.count += mine;
                for (TLRPC.TL_searchResultPosition x : res.positions) {
                    x.offset += mine; // what is encrypted is newer than what is not
                }
                Utilities.stageQueue.postRunnable(() -> done.run(res, null));
            });
        });
    }
}
