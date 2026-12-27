/*
 * Spidergram: end-to-end encryption for chosen Telegram group chats.
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram;

import android.os.SystemClock;
import android.text.TextUtils;

import org.telegram.SQLite.SQLiteCursor;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MediaDataController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.NativeByteBuffer;
import org.telegram.tgnet.RequestDelegate;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Searching in chats with encryption. Telegram's servers look through what they have, which is
 * ciphertext, so encrypted messages are looked for in this phone's database; what the servers find
 * (messages from before the encryption, too old to be on the phone) is added. Without Telegram the
 * phone alone answers.
 *
 * Works below the app's own search: it answers the same requests (ConnectionsManager asks here first),
 * so every place that searches in a chat finds encrypted messages, tags included.
 */
public final class SpiderSearch {

    private static final int BATCH = 500;
    private static final int MAX_FOUND = 500;
    private static final int MAX_GLOBAL = 8;
    private static final int SERVER_LIMIT = 100;
    private static final long SERVER_WAIT_MS = 5_000;
    private static final long GLOBAL_SCAN_MS = 3_000;

    private SpiderSearch() {
    }

    /** Goes to Telegram as it is. */
    private static final class Plain extends TLRPC.TL_messages_search {
    }

    private static final class PlainGlobal extends TLRPC.TL_messages_searchGlobal {
    }

    /** A message that matches: on this phone, or (with its object) known to the server only. */
    private static final class Hit {
        final long dialogId;
        final int id;
        final int date;
        final TLRPC.Message server;

        Hit(long dialogId, int id, int date, TLRPC.Message server) {
            this.dialogId = dialogId;
            this.id = id;
            this.date = date;
            this.server = server;
        }
    }

    /** The last search in a chat: its next pages come from here. */
    private static final class Found {
        String key;
        ArrayList<Hit> hits;
        final ArrayList<TLRPC.User> users = new ArrayList<>();
        final ArrayList<TLRPC.Chat> chats = new ArrayList<>();
    }

    private static volatile Found last;

    /** The newest search in a chat and in all chats: the older ones stop, nobody waits for them any more. */
    private static final AtomicInteger[] newest = {new AtomicInteger(), new AtomicInteger()};

    /** ConnectionsManager: true if the answer to this request will come from here. Network thread. */
    public static boolean answer(int account, TLObject request, RequestDelegate done) {
        if (!SpiderKeys.hasAny()) {
            return false;
        }
        try {
            if (SpiderGallery.answer(account, request, done)) {
                return true;
            } else if (request.getClass() == TLRPC.TL_messages_search.class) {
                return inChatOnly(account, (TLRPC.TL_messages_search) request, done);
            } else if (request.getClass() == TLRPC.TL_messages_searchGlobal.class) {
                return everywhere(account, (TLRPC.TL_messages_searchGlobal) request, done);
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
        return false;
    }

    // ---- in one chat ------------------------------------------------------------------------------------

    /** In an encrypted chat the words go nowhere, whatever happens here: a search that cannot be done finds nothing. */
    private static boolean inChatOnly(int account, TLRPC.TL_messages_search r, RequestDelegate done) {
        AtomicBoolean answered = new AtomicBoolean();
        RequestDelegate once = (response, error) -> {
            if (answered.compareAndSet(false, true)) {
                done.run(response, error);
            }
        };
        try {
            if (inChat(account, r, once)) {
                return true;
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
        if (TextUtils.isEmpty(r.q) || !Spidergram.isEncrypted(account, DialogObject.getPeerDialogId(r.peer), r.top_msg_id)) {
            return false;
        }
        Utilities.stageQueue.postRunnable(() -> once.run(new TLRPC.TL_messages_messages(), null));
        return true;
    }

    private static boolean inChat(int account, TLRPC.TL_messages_search r, RequestDelegate done) {
        long dialogId = DialogObject.getPeerDialogId(r.peer);
        int type = SpiderGallery.typeOf(r.filter); // a search in one of the chat's tabs
        if (TextUtils.isEmpty(r.q) || r.q.trim().isEmpty() || type == -1 && !(r.filter instanceof TLRPC.TL_inputMessagesFilterEmpty) || r.saved_peer_id != null
                || r.saved_reaction != null && !r.saved_reaction.isEmpty() || dialogId == 0 || !SpiderKeys.hasKeys(account, dialogId)) {
            return false;
        }
        long from = r.from_id == null ? 0 : DialogObject.getPeerDialogId(r.from_id);
        String key = account + ":" + dialogId + ":" + from + ":" + r.top_msg_id + ":" + r.min_date + ":" + r.max_date + ":" + type + ":" + r.q;
        Found before = last;
        if ((r.offset_id != 0 || r.add_offset > 0) && before != null && key.equals(before.key)) {
            page(account, before, r, done);
            return true;
        }
        Found found = new Found();
        found.key = key;
        ArrayList<Hit> server = new ArrayList<>();
        int serial = newest[0].incrementAndGet();
        both(account, next -> {
            Scan s = new Scan(account, dialogId, words(r.q), MAX_FOUND, () -> newest[0].get() != serial);
            s.from = from;
            s.type = type;
            s.topic = r.top_msg_id;
            s.minDate = r.min_date;
            s.maxDate = r.max_date;
            s.run(next);
        }, next -> {
            if (Spidergram.isEncrypted(account, dialogId, r.top_msg_id)) {
                // Keep search query off Telegram's servers while this chat/topic is encrypted.
                next.run(null);
                return;
            }
            Plain p = new Plain();
            p.peer = r.peer;
            p.q = r.q;
            p.from_id = r.from_id;
            p.top_msg_id = r.top_msg_id;
            p.flags = r.flags;
            p.filter = r.filter;
            p.min_date = r.min_date;
            p.max_date = r.max_date;
            p.limit = SERVER_LIMIT;
            ConnectionsManager.getInstance(account).sendRequest(p, (response, error) -> {
                if (response instanceof TLRPC.messages_Messages) {
                    add(server, found, (TLRPC.messages_Messages) response, type);
                }
                next.run(null);
            }, ConnectionsManager.RequestFlagFailOnServerErrors);
        }, local -> {
            synchronized (found) {
                found.hits = merge(local, server);
            }
            last = found;
            page(account, found, r, done);
        });
        return true;
    }

    private static void page(int account, Found found, TLRPC.TL_messages_search r, RequestDelegate done) {
        ArrayList<Hit> all = found.hits;
        int at = 0;
        if (r.offset_id != 0) {
            at = all.size();
            for (int i = 0; i < all.size(); i++) {
                if (all.get(i).id == r.offset_id) {
                    at = i + 1;
                    break;
                }
            }
        }
        at = Math.min(all.size(), at + r.add_offset);
        int to = Math.max(0, Math.min(all.size(), at + (r.limit <= 0 ? 20 : r.limit)));
        List<Hit> hits = new ArrayList<>(all.subList(Math.min(to, Math.max(0, at)), to));
        load(account, hits, messages -> {
            TLRPC.TL_messages_messagesSlice out = new TLRPC.TL_messages_messagesSlice();
            out.count = all.size();
            out.messages.addAll(messages);
            people(account, out, found.users, found.chats);
            Utilities.stageQueue.postRunnable(() -> done.run(out, null));
        });
    }

    // ---- in all chats -------------------------------------------------------------------------------------

    private static boolean everywhere(int account, TLRPC.TL_messages_searchGlobal r, RequestDelegate done) {
        if (TextUtils.isEmpty(r.q) || r.q.trim().isEmpty() || !(r.filter instanceof TLRPC.TL_inputMessagesFilterEmpty) || r.broadcasts_only || r.community != null || r.offset_id > 0) {
            return false;
        }
        if (r.offset_id < 0) {
            // The page before ended with a message of this phone only, so there was nothing more.
            Utilities.stageQueue.postRunnable(() -> done.run(new TLRPC.TL_messages_messages(), null));
            return true;
        }
        long uid = SpiderKeys.uidOf(account);
        ArrayList<Long> dialogs = new ArrayList<>();
        for (SpiderKeys.ChatRef ref : SpiderKeys.allEncryptedDialogs()) {
            if (ref.ownerUid != uid) {
                continue;
            }
            long d = ref.dialogId;
            TLRPC.Dialog dialog = MessagesController.getInstance(account).dialogs_dict.get(d);
            if (dialog != null && !(r.users_only && d < 0) && !(r.groups_only && d > 0) && !(r.folder_id == 1 && dialog.folder_id != 1)) {
                dialogs.add(d);
            }
        }
        if (dialogs.isEmpty()) {
            return false;
        }
        final TLRPC.messages_Messages[] answer = new TLRPC.messages_Messages[1];
        int serial = newest[1].incrementAndGet();
        both(account, next -> scanAll(account, dialogs, 0, words(r.q), serial, new ArrayList<>(), next), next -> {
            PlainGlobal p = new PlainGlobal();
            p.flags = r.flags;
            p.groups_only = r.groups_only;
            p.users_only = r.users_only;
            p.folder_id = r.folder_id;
            p.q = r.q;
            p.filter = r.filter;
            p.min_date = r.min_date;
            p.max_date = r.max_date;
            p.offset_peer = r.offset_peer;
            p.limit = r.limit;
            ConnectionsManager.getInstance(account).sendRequest(p, (response, error) -> {
                if (response instanceof TLRPC.messages_Messages) {
                    answer[0] = (TLRPC.messages_Messages) response;
                }
                next.run(null);
            }, ConnectionsManager.RequestFlagFailOnServerErrors);
        }, local -> {
            ArrayList<Hit> hits = new ArrayList<>(local);
            Collections.sort(hits, SpiderSearch::newerFirst);
            while (hits.size() > MAX_GLOBAL) {
                hits.remove(hits.size() - 1);
            }
            TLRPC.messages_Messages res = answer[0] == null ? new TLRPC.TL_messages_messages() : answer[0];
            load(account, hits, messages -> {
                boolean more = res.messages.size() >= r.limit;
                HashSet<String> known = new HashSet<>();
                for (TLRPC.Message m : res.messages) {
                    known.add(MessageObject.getDialogId(m) + ":" + m.id);
                }
                for (int i = messages.size() - 1; i >= 0; i--) {
                    if (known.contains(MessageObject.getDialogId(messages.get(i)) + ":" + messages.get(i).id)) {
                        messages.remove(i);
                    }
                }
                TLRPC.Message end = null;
                if (more) {
                    // The app takes a page that is not full for the last one and asks for the next one from its
                    // last message, which has to be one of the server's: what the phone found takes the places of
                    // the oldest ones of the server, and they come again at the top of the next page.
                    int keep = Math.max(1, r.limit - messages.size());
                    if (res.messages.size() > keep) {
                        res.messages.subList(keep, res.messages.size()).clear();
                        res.next_rate = res.messages.get(keep - 1).date;
                    }
                    end = res.messages.remove(res.messages.size() - 1);
                } else if (!messages.isEmpty() && res.messages.size() + messages.size() == r.limit) {
                    messages.remove(messages.size() - 1); // a full page would look as if there were more
                }
                res.messages.addAll(messages);
                Collections.sort(res.messages, (a, b) -> Integer.compare(b.date, a.date));
                if (end != null) {
                    res.messages.add(end);
                }
                res.count = Math.max(res.count, 0) + messages.size();
                people(account, res, new ArrayList<>(), new ArrayList<>());
                Utilities.stageQueue.postRunnable(() -> done.run(res, null));
            });
        });
        return true;
    }

    /** One chat after another, a share of the time for each: this list is searched at every letter typed. */
    private static void scanAll(int account, List<Long> dialogs, int index, String[] words, int serial, ArrayList<Hit> hits, Utilities.Callback<ArrayList<Hit>> done) {
        if (index >= dialogs.size()) {
            done.run(hits);
            return;
        }
        long until = SystemClock.elapsedRealtime() + Math.max(300, GLOBAL_SCAN_MS / dialogs.size());
        new Scan(account, dialogs.get(index), words, MAX_GLOBAL, () -> newest[1].get() != serial || SystemClock.elapsedRealtime() > until).run(found -> {
            hits.addAll(found);
            scanAll(account, dialogs, index + 1, words, serial, hits, done);
        });
    }

    // ---- the phone and the server together -------------------------------------------------------------------

    private interface Part {
        void run(Utilities.Callback<ArrayList<Hit>> next);
    }

    private interface Stop {
        boolean now();
    }

    /** Runs both at once; the server gets a few seconds, the phone as long as it takes. */
    private static void both(int account, Part phone, Part server, Utilities.Callback<ArrayList<Hit>> done) {
        final ArrayList<Hit> local = new ArrayList<>();
        final boolean[] state = new boolean[3]; // phone, server, over
        final Runnable look = () -> {
            synchronized (state) {
                if (state[2] || !state[0] || !state[1]) {
                    return;
                }
                state[2] = true;
            }
            done.run(local);
        };
        phone.run(hits -> {
            synchronized (state) {
                local.addAll(hits);
                state[0] = true;
            }
            look.run();
        });
        Runnable serverDone = () -> {
            synchronized (state) {
                state[1] = true;
            }
            look.run();
        };
        if (SpiderRelay.telegramDown(account)) {
            serverDone.run();
            return;
        }
        server.run(x -> serverDone.run());
        Utilities.stageQueue.postRunnable(serverDone, SERVER_WAIT_MS);
    }

    private static int newerFirst(Hit a, Hit b) {
        return SpiderRelay.newerFirst(a.date, a.id, b.date, b.id);
    }

    private static void add(ArrayList<Hit> server, Found found, TLRPC.messages_Messages res, int type) {
        synchronized (found) {
            if (found.hits != null) {
                return; // too late: the search has been answered without the server
            }
            for (TLRPC.Message m : res.messages) {
                if (!(m instanceof TLRPC.TL_messageEmpty) && (type != MediaDataController.MEDIA_FILE || SpiderGallery.fits(m, type))) {
                    server.add(new Hit(MessageObject.getDialogId(m), m.id, m.date, m));
                }
            }
            found.users.addAll(res.users);
            found.chats.addAll(res.chats);
        }
    }

    private static ArrayList<Hit> merge(ArrayList<Hit> local, ArrayList<Hit> server) {
        HashSet<String> known = new HashSet<>();
        ArrayList<Hit> out = new ArrayList<>();
        for (ArrayList<Hit> list : new ArrayList[]{new ArrayList<>(local), new ArrayList<>(server)}) {
            for (Object o : list) {
                Hit h = (Hit) o;
                if (known.add(h.dialogId + ":" + h.id)) {
                    out.add(h);
                }
            }
        }
        Collections.sort(out, SpiderSearch::newerFirst);
        return out;
    }

    /** The people and chats named in the messages, as a server would send them along. Storage queue. */
    static void people(int account, TLRPC.messages_Messages out, List<TLRPC.User> users, List<TLRPC.Chat> chats) {
        MessagesController controller = MessagesController.getInstance(account);
        HashMap<Long, TLRPC.User> u = new HashMap<>();
        HashMap<Long, TLRPC.Chat> c = new HashMap<>();
        for (TLRPC.User x : users) {
            u.put(x.id, x);
        }
        for (TLRPC.Chat x : chats) {
            c.put(x.id, x);
        }
        for (TLRPC.User x : out.users) {
            u.put(x.id, x);
        }
        for (TLRPC.Chat x : out.chats) {
            c.put(x.id, x);
        }
        for (TLRPC.Message m : out.messages) {
            long[] ids = {MessageObject.getDialogId(m), m.from_id == null ? 0 : MessageObject.getPeerId(m.from_id),
                    m.fwd_from == null || m.fwd_from.from_id == null ? 0 : MessageObject.getPeerId(m.fwd_from.from_id)};
            for (long id : ids) {
                if (id > 0 && !u.containsKey(id)) {
                    TLRPC.User x = controller.getUser(id);
                    if (x == null) {
                        x = MessagesStorage.getInstance(account).getUser(id);
                    }
                    if (x != null) {
                        u.put(id, x);
                    }
                } else if (id < 0 && !c.containsKey(-id)) {
                    TLRPC.Chat x = controller.getChat(-id);
                    if (x == null) {
                        x = MessagesStorage.getInstance(account).getChat(-id);
                    }
                    if (x != null) {
                        c.put(-id, x);
                    }
                }
            }
        }
        out.users.clear();
        out.users.addAll(u.values());
        out.chats.clear();
        out.chats.addAll(c.values());
    }

    // ---- this phone's database ----------------------------------------------------------------------------------

    private static TLRPC.Message read(int account, long dialogId, SQLiteCursor cursor) throws Exception {
        NativeByteBuffer data = cursor.byteBufferValue(0);
        if (data == null) {
            return null;
        }
        TLRPC.Message m = TLRPC.Message.TLdeserialize(data, data.readInt32(false), false);
        if (m != null) {
            m.readAttachPath(data, UserConfig.getInstance(account).getClientUserId());
            m.id = cursor.intValue(1);
            m.date = cursor.intValue(2);
            MessageObject.setUnreadFlags(m, cursor.intValue(3));
            m.send_state = cursor.intValue(4);
            m.dialog_id = dialogId;
        }
        data.reuse();
        return m;
    }

    /** Goes through the messages of a chat from the newest to the oldest, some at a time: others use the database too. */
    private static final class Scan {
        private final int account;
        private final long dialogId;
        private final String[] words;
        private final int max;
        private final Stop stop;
        private final boolean forum;
        private final ArrayList<Hit> hits = new ArrayList<>();
        private int offset;
        long from;
        int topic;
        int type = -1;
        int minDate;
        int maxDate;

        Scan(int account, long dialogId, String[] words, int max, Stop stop) {
            this.account = account;
            this.dialogId = dialogId;
            this.words = words;
            this.max = max;
            this.stop = stop;
            this.forum = dialogId < 0 && ChatObject.isForum(MessagesController.getInstance(account).getChat(-dialogId));
        }

        void run(Utilities.Callback<ArrayList<Hit>> done) {
            final MessagesStorage storage = MessagesStorage.getInstance(account);
            storage.getStorageQueue().postRunnable(() -> {
                int rows = 0;
                SQLiteCursor cursor = null;
                try {
                    String dates = (minDate > 0 ? " AND date >= " + minDate : "") + (maxDate > 0 ? " AND date <= " + maxDate : "");
                    cursor = storage.getDatabase().queryFinalized("SELECT data, mid, date, read_state, send_state FROM messages_v2 WHERE uid = " + dialogId + dates
                            + " ORDER BY date DESC, mid DESC LIMIT " + BATCH + " OFFSET " + offset);
                    while (cursor.next() && hits.size() < max) {
                        rows++;
                        TLRPC.Message m = read(account, dialogId, cursor);
                        if (m != null && fits(m)) {
                            hits.add(new Hit(dialogId, m.id, m.date, null));
                        }
                    }
                } catch (Throwable e) {
                    FileLog.e(e);
                } finally {
                    if (cursor != null) {
                        cursor.dispose();
                    }
                }
                offset += rows;
                if (rows < BATCH || hits.size() >= max || stop.now()) {
                    done.run(hits);
                } else {
                    run(done);
                }
            });
        }

        private boolean fits(TLRPC.Message m) {
            if (m.action != null && !(m.action instanceof TLRPC.TL_messageActionEmpty)) {
                return false;
            }
            if (SpiderCodec.looksEncrypted(m.message)) {
                return false;
            }
            if (from != 0 && (m.from_id == null ? dialogId > 0 && !m.out ? dialogId : UserConfig.getInstance(account).getClientUserId() : MessageObject.getPeerId(m.from_id)) != from) {
                return false;
            }
            if (topic != 0 && !(forum ? MessageObject.getTopicId(account, m, true) == topic
                    : m.id == topic || m.reply_to != null && (m.reply_to.reply_to_top_id == topic || m.reply_to.reply_to_msg_id == topic))) {
                return false;
            }
            if (type != -1 && !SpiderGallery.fits(m, type)) {
                return false;
            }
            return matches(m.message, words) || m.media != null && m.media.document != null && matches(FileLoader.getDocumentFileName(m.media.document), words)
                    || matches(SpiderBoards.words(m.media), words) || matches(SpiderRich.textOf(m), words);
        }
    }

    /** Reads the messages of a page again, in their order. */
    private static void load(int account, List<Hit> hits, Utilities.Callback<ArrayList<TLRPC.Message>> done) {
        final MessagesStorage storage = MessagesStorage.getInstance(account);
        storage.getStorageQueue().postRunnable(() -> {
            ArrayList<TLRPC.Message> out = new ArrayList<>();
            for (Hit h : hits) {
                if (h.server != null) {
                    out.add(h.server);
                    continue;
                }
                SQLiteCursor cursor = null;
                try {
                    cursor = storage.getDatabase().queryFinalized("SELECT data, mid, date, read_state, send_state FROM messages_v2 WHERE uid = " + h.dialogId + " AND mid = " + h.id);
                    if (cursor.next()) {
                        TLRPC.Message m = read(account, h.dialogId, cursor);
                        if (m != null) {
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
            }
            done.run(out);
        });
    }

    // ---- matching ---------------------------------------------------------------------------------------------------

    private static String plain(String s) {
        return s.toLowerCase(Locale.ROOT).replace('ё', 'е');
    }

    static String[] words(String query) {
        return plain(query.trim()).split("\\s+");
    }

    /** Every word of the query begins a word of the text, as Telegram's servers see it. */
    static boolean matches(String text, String[] words) {
        if (TextUtils.isEmpty(text)) {
            return false;
        }
        String t = plain(text);
        for (String w : words) {
            boolean found = false;
            for (int at = t.indexOf(w); at >= 0 && !found; at = t.indexOf(w, at + 1)) {
                found = at == 0 || !Character.isLetterOrDigit(w.charAt(0)) || !Character.isLetterOrDigit(t.charAt(at - 1));
            }
            if (!found) {
                return false;
            }
        }
        return true;
    }
}
