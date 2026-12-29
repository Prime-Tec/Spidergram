/*
 * Spidergram: end-to-end encryption for chosen Telegram group chats.
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram;

import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;

import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_update;
import org.telegram.ui.Components.poll.PollSendParams;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Polls and checklists in encrypted chats.
 *
 * The message travels as an encrypted text with the poll or the list next to it ({@link SpiderExtras}). What people do
 * with it (a vote, a mark, one more option) travels as a letter over the backup channel, also when Telegram is
 * connected: Telegram could not count votes it cannot read. {@link SpiderBoard} knows the rules. This class keeps the
 * polls and lists of this phone, puts them into their messages, and answers the app in place of the server.
 */
public final class SpiderBoards {

    /** Under the switches of a new poll. */
    public static final String NAMES_NOTE = SpiderStrings.POLL_NAMES;

    private static final String FILE = "spidergram_boards.db";
    private static final int MAX_BOARDS = 3000;
    private static final int MAX_LOADED = 200;

    private static final Object lock = new Object();
    private static boolean opened;
    private static int newRows;
    /** Null if it cannot be opened: then all this lives until the app is closed. */
    private static SQLiteDatabase database;
    /** Those used last, see {@link #key}. */
    private static final LinkedHashMap<String, SpiderBoard> boards = new LinkedHashMap<String, SpiderBoard>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, SpiderBoard> eldest) {
            return database != null && size() > MAX_LOADED;
        }
    };

    /** One message that shows a poll or a list; a copy made by Telegram's servers is one more. */
    private static final class Place {
        final long ownerUid;
        final long dialogId;
        final int msgId;
        final long home;
        final long id;

        Place(long ownerUid, long dialogId, int msgId, long home, long id) {
            this.ownerUid = ownerUid;
            this.dialogId = dialogId;
            this.msgId = msgId;
            this.home = home;
            this.id = id;
        }

        boolean of(SpiderBoard b) {
            return id == b.id && home == b.home && ownerUid == b.ownerUid;
        }
    }

    private static final HashMap<String, Place> places = new HashMap<>();

    private SpiderBoards() {
    }

    // ---- kept on this phone ------------------------------------------------------------------------------------

    /** The chat is part of it: a letter of one chat never reaches what belongs to another one. */
    private static String key(long ownerUid, long home, long id) {
        return ownerUid + ":" + home + ":" + id;
    }

    private static String placeKey(long ownerUid, long dialogId, int msgId) {
        return ownerUid + ":" + dialogId + ":" + msgId;
    }

    /** Caller holds the lock. */
    private static void open() {
        if (opened) {
            return;
        }
        opened = true;
        try {
            SQLiteDatabase db = SQLiteDatabase.openDatabase(new File(ApplicationLoader.getFilesDirFixed(), FILE).getAbsolutePath(), null,
                    SQLiteDatabase.CREATE_IF_NECESSARY | SQLiteDatabase.ENABLE_WRITE_AHEAD_LOGGING);
            db.execSQL("CREATE TABLE IF NOT EXISTS boards(owner INTEGER, home INTEGER, id INTEGER, kind INTEGER, touched INTEGER, data BLOB, PRIMARY KEY(owner, home, id))");
            db.execSQL("CREATE TABLE IF NOT EXISTS places(owner INTEGER, dialog INTEGER, mid INTEGER, home INTEGER, id INTEGER, PRIMARY KEY(owner, dialog, mid))");
            database = db;
            trim();
            try (Cursor c = db.rawQuery("SELECT owner, dialog, mid, home, id FROM places", null)) {
                while (c.moveToNext()) {
                    Place p = new Place(c.getLong(0), c.getLong(1), c.getInt(2), c.getLong(3), c.getLong(4));
                    places.put(placeKey(p.ownerUid, p.dialogId, p.msgId), p);
                }
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    /** Drops the oldest beyond the limit, first those whose message never came. Caller holds the lock. */
    private static void trim() {
        newRows = 0;
        database.execSQL("DELETE FROM boards WHERE rowid IN (SELECT rowid FROM boards ORDER BY kind = 0, touched DESC LIMIT -1 OFFSET " + MAX_BOARDS + ")");
        database.execSQL("DELETE FROM places WHERE NOT EXISTS (SELECT 1 FROM boards b WHERE b.owner = places.owner AND b.home = places.home AND b.id = places.id)");
    }

    /** Null if this phone knows nothing about it. Caller holds the lock. */
    private static SpiderBoard load(long ownerUid, long home, long id) {
        open();
        String key = key(ownerUid, home, id);
        SpiderBoard b = boards.get(key);
        if (b != null || database == null) {
            return b;
        }
        try (Cursor c = database.rawQuery("SELECT data FROM boards WHERE owner = " + ownerUid + " AND home = " + home + " AND id = " + id, null)) {
            if (c.moveToNext()) {
                b = SpiderBoard.restore(ownerUid, home, id, c.getBlob(0));
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
        return b == null ? null : keep(b);
    }

    private static SpiderBoard loadOrNew(long ownerUid, long home, long id) {
        SpiderBoard b = load(ownerUid, home, id);
        return b == null ? keep(new SpiderBoard(ownerUid, home, id)) : b;
    }

    private static SpiderBoard keep(SpiderBoard b) {
        final long ownerUid = b.ownerUid;
        final long home = b.home;
        b.admins = uid -> {
            int account = SpiderAuto.accountFor(ownerUid);
            return account >= 0 && SpiderAuto.isChatAdmin(account, home, uid);
        };
        boards.put(key(ownerUid, home, b.id), b);
        return b;
    }

    private static void save(SpiderBoard b) {
        if (database == null) {
            return;
        }
        try {
            database.execSQL("INSERT OR REPLACE INTO boards(owner, home, id, kind, touched, data) VALUES(?, ?, ?, ?, ?, ?)",
                    new Object[]{b.ownerUid, b.home, b.id, (long) b.kind, SpiderKeys.now(), b.save()});
            if (++newRows > 500) {
                trim();
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    /** This message shows this poll or list. */
    private static void place(SpiderBoard b, long dialogId, int msgId) {
        if (dialogId == 0 || msgId == 0) {
            return;
        }
        open();
        Place before = places.get(placeKey(b.ownerUid, dialogId, msgId));
        if (before != null && before.of(b)) {
            return;
        }
        places.put(placeKey(b.ownerUid, dialogId, msgId), new Place(b.ownerUid, dialogId, msgId, b.home, b.id));
        if (database != null) {
            try {
                database.execSQL("INSERT OR REPLACE INTO places(owner, dialog, mid, home, id) VALUES(" + b.ownerUid + ", " + dialogId + ", " + msgId + ", " + b.home + ", " + b.id + ")");
            } catch (Throwable e) {
                FileLog.e(e);
            }
        }
    }

    static void forgetAccount(long ownerUid) {
        if (ownerUid == 0) {
            return;
        }
        synchronized (lock) {
            open();
            String prefix = ownerUid + ":";
            for (Iterator<String> it = boards.keySet().iterator(); it.hasNext(); ) {
                if (it.next().startsWith(prefix)) {
                    it.remove();
                }
            }
            for (Iterator<String> it = places.keySet().iterator(); it.hasNext(); ) {
                if (it.next().startsWith(prefix)) {
                    it.remove();
                }
            }
            if (database != null) {
                try {
                    database.execSQL("DELETE FROM boards WHERE owner = " + ownerUid);
                    database.execSQL("DELETE FROM places WHERE owner = " + ownerUid);
                } catch (Throwable e) {
                    FileLog.e(e);
                }
            }
        }
    }

    /** The time by Telegram's clock: it is the same on all phones, whatever their own ones say. */
    private static int now(long ownerUid) {
        int account = SpiderAuto.accountFor(ownerUid);
        return account < 0 ? (int) SpiderKeys.now() : ConnectionsManager.getInstance(account).getCurrentTime();
    }

    // ---- messages that are read ----------------------------------------------------------------------------------

    /**
     * Spidergram and SpiderRelay: an encrypted message has been opened, its text is in m already. If there is a poll or a
     * checklist in it, that takes its place, with everything people have done with it so far.
     *
     * @param home   the chat whose key opened it
     * @param author who sealed it, 0 = in the name of the chat
     * @param date   when it was sent there
     */
    static void show(long ownerUid, TLRPC.Message m, long dialogId, SpiderExtras extras, long home, long author, boolean mine, int date) {
        if (ownerUid == 0 || extras == null || !extras.hasBoard()) {
            return;
        }
        try {
            int now = now(ownerUid);
            synchronized (lock) {
                SpiderBoard b = register(ownerUid, extras, home, author, mine, date);
                if (m.date <= now + 10) { // the numbers of scheduled messages are a row of their own
                    place(b, dialogId, m.id);
                }
                fill(m, b, now);
            }
        } catch (Throwable e) {
            FileLog.e(e); // the readable text stays
        }
    }

    /** Caller holds the lock. */
    private static SpiderBoard register(long ownerUid, SpiderExtras extras, long home, long author, boolean mine, int date) {
        int kind = extras.poll != null ? SpiderBoard.POLL : SpiderBoard.LIST;
        byte[] content = extras.poll != null ? extras.poll.pack() : extras.todo.pack();
        SpiderBoard b = loadOrNew(ownerUid, home, SpiderBoard.idOf(Spidergram.wireChatId(ownerUid, home), author, kind, content));
        if (b.set(kind, extras.poll, extras.todo, author, mine, date)) {
            save(b);
        }
        return b;
    }

    /** Puts the poll or list as it is now into its message. Caller holds the lock. */
    private static void fill(TLRPC.Message m, SpiderBoard b, int now) {
        if (b.kind == SpiderBoard.POLL) {
            m.media = pollMedia(b, now);
            m.message = b.poll.caption;
            m.entities = new ArrayList<>(b.poll.captionEntities);
            m.invert_media = true; // the words stand above the poll, as the app sends them
        } else {
            m.media = b.listNow();
            m.message = "";
            m.entities = new ArrayList<>();
            if (b.edited() != 0) {
                m.edit_date = b.edited();
                m.edit_hide = false;
                m.flags |= TLRPC.MESSAGE_FLAG_EDITED;
            }
        }
        m.flags |= TLRPC.MESSAGE_FLAG_HAS_MEDIA;
        if (m.entities.isEmpty()) {
            m.flags &= ~TLRPC.MESSAGE_FLAG_HAS_ENTITIES;
        } else {
            m.flags |= TLRPC.MESSAGE_FLAG_HAS_ENTITIES;
        }
    }

    private static TLRPC.TL_messageMediaPoll pollMedia(SpiderBoard b, int now) {
        TLRPC.TL_messageMediaPoll media = new TLRPC.TL_messageMediaPoll();
        media.poll = b.pollNow(now);
        media.results = b.resultsNow(now);
        return media;
    }

    // ---- messages that are sent -----------------------------------------------------------------------------------

    private static <V> Map<Long, V> recent() {
        return Collections.synchronizedMap(new LinkedHashMap<Long, V>() {
            @Override
            protected boolean removeEldestEntry(Map.Entry<Long, V> eldest) {
                return size() > 100;
            }
        });
    }

    /** By random_id: what the request to Telegram has no room for (the results or marks of what is sent on). */
    private static final Map<Long, TLRPC.MessageMedia> originals = recent();
    /** By random_id: the poll or list of a message of ours that has left, or is about to. */
    private static final Map<Long, String> sealed = recent();

    static boolean isBoard(TLRPC.InputMedia media) {
        return media instanceof TLRPC.TL_inputMediaPoll || media instanceof TLRPC.TL_inputMediaTodo;
    }

    /** SpiderRelay.sendInstead: this request is about to be made out of this message. */
    static void prepare(TLObject request, TLRPC.Message message) {
        if (message == null || !(request instanceof TLRPC.TL_messages_sendMedia)) {
            return;
        }
        TLRPC.TL_messages_sendMedia r = (TLRPC.TL_messages_sendMedia) request;
        if (r.random_id != 0 && isBoard(r.media)) {
            originals.put(r.random_id, message.media);
        }
    }

    /** Puts the poll or list of an outgoing message into what is going to be encrypted. */
    static void pack(SpiderExtras extras, TLRPC.InputMedia media, String caption, ArrayList<TLRPC.MessageEntity> entities, long randomId) throws Spidergram.Blocked {
        TLRPC.MessageMedia original = randomId == 0 ? null : originals.get(randomId);
        long nonce = randomId != 0 ? randomId : Utilities.random.nextLong();
        if (media instanceof TLRPC.TL_inputMediaTodo) {
            List<TLRPC.TodoCompletion> done = original instanceof TLRPC.TL_messageMediaToDo ? ((TLRPC.TL_messageMediaToDo) original).completions : null;
            SpiderBoard.Tasks t = SpiderBoard.Tasks.of(((TLRPC.TL_inputMediaTodo) media).todo, done);
            t.nonce = nonce;
            extras.todo = t;
            return;
        }
        TLRPC.TL_inputMediaPoll in = (TLRPC.TL_inputMediaPoll) media;
        if (in.attached_media != null || in.solution_media != null || hasMedia(in.poll)) {
            throw new Spidergram.Blocked("board_media");
        }
        TLRPC.PollResults results = original instanceof TLRPC.TL_messageMediaPoll ? ((TLRPC.TL_messageMediaPoll) original).results : null;
        SpiderBoard.Poll p = SpiderBoard.Poll.of(in.poll, results, in.correct_answers, SpiderBoard.text(in.solution, in.solution_entities), SpiderBoard.text(caption, entities));
        if (p.has(SpiderBoard.Poll.QUIZ) && !p.has(SpiderBoard.Poll.CLOSED) && p.correct.isEmpty()) {
            throw new Spidergram.Blocked("board_quiz");
        }
        p.nonce = nonce;
        extras.poll = p;
    }

    /** True if this poll of an ordinary chat can be made once more in an encrypted one ({@link #again}). */
    static boolean canPack(TLRPC.TL_messageMediaPoll media) {
        TLRPC.Poll poll = media.poll;
        if (poll == null || media.attached_media != null && !(media.attached_media instanceof TLRPC.TL_messageMediaEmpty)
                || media.results != null && media.results.solution_media != null || hasMedia(poll)) {
            return false;
        }
        if (!poll.quiz || poll.closed) {
            return true;
        }
        if (media.results != null) {
            for (TLRPC.PollAnswerVoters v : media.results.results) {
                if (v.correct) {
                    return true;
                }
            }
        }
        return false; // the right answer is told only to those who have voted
    }

    private static boolean hasMedia(TLRPC.Poll poll) {
        for (TLRPC.PollAnswer a : poll.answers) {
            if (a.input_media != null || a.media != null && !(a.media instanceof TLRPC.TL_messageMediaEmpty)) {
                return true;
            }
        }
        return false;
    }

    /** The same as words, for builds that do not know polls in encrypted chats; not full = only what it is about. */
    static String readable(SpiderExtras extras, boolean full) {
        StringBuilder s = new StringBuilder();
        ArrayList<String> lines = new ArrayList<>();
        if (extras.poll != null) {
            for (SpiderBoard.Option o : extras.poll.options) {
                lines.add(o.text.text);
            }
            words(s, true, extras.poll.question.text, full ? lines : null);
        } else {
            for (TLRPC.TodoItem item : extras.todo.items) {
                lines.add(item.title.text);
            }
            words(s, false, extras.todo.title.text, full ? lines : null);
        }
        return s.append("\n\n").append(extras.poll != null ? SpiderStrings.POLL_NEEDS_UPDATE : SpiderStrings.LIST_NEEDS_UPDATE).toString();
    }

    private static void words(StringBuilder s, boolean poll, String title, List<String> lines) {
        s.append(poll ? "📊 " : "☑️ ").append(title);
        for (int i = 0; lines != null && i < lines.size(); i++) {
            s.append('\n').append(poll ? i + 1 + ". " : "• ").append(lines.get(i));
        }
    }

    /** What a poll or a checklist says, null for anything else (the search; copies for secret chats). */
    static String words(TLRPC.MessageMedia media) {
        StringBuilder s = new StringBuilder();
        ArrayList<String> lines = new ArrayList<>();
        if (media instanceof TLRPC.TL_messageMediaPoll) {
            TLRPC.Poll poll = ((TLRPC.TL_messageMediaPoll) media).poll;
            for (TLRPC.PollAnswer a : poll.answers) {
                lines.add(a.text == null ? "" : a.text.text);
            }
            words(s, true, poll.question == null ? "" : poll.question.text, lines);
            return s.toString();
        } else if (media instanceof TLRPC.TL_messageMediaToDo) {
            TLRPC.TodoList list = ((TLRPC.TL_messageMediaToDo) media).todo;
            for (TLRPC.TodoItem item : list.list) {
                lines.add(item.title == null ? "" : item.title.text);
            }
            words(s, false, list.title == null ? "" : list.title.text, lines);
            return s.toString();
        }
        return null;
    }

    /** Spidergram: a message of ours with this inside has just been sealed (again, if it is a retry). */
    static void onSealed(long ownerUid, long randomId, SpiderExtras extras, long home, long author) {
        if (randomId == 0 || extras == null || !extras.hasBoard()) {
            return;
        }
        try {
            int now = now(ownerUid);
            synchronized (lock) {
                SpiderBoard b = register(ownerUid, extras, home, author, true, now);
                sealed.put(randomId, key(ownerUid, home, b.id));
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    /** Caller holds the lock. */
    private static SpiderBoard sealedAs(long ownerUid, long randomId) {
        String key = randomId == 0 ? null : sealed.get(randomId);
        if (key == null || !key.startsWith(ownerUid + ":")) {
            return null;
        }
        String[] parts = key.split(":");
        return load(ownerUid, Long.parseLong(parts[1]), Long.parseLong(parts[2]));
    }

    /**
     * Spidergram.onSent: Telegram has our message and it has its number now. The one on the screen still shows the poll as
     * it was made: with a number of this phone, and without the time it ends.
     */
    static void onSent(long ownerUid, long dialogId, TLRPC.Message message) {
        int now = now(ownerUid);
        synchronized (lock) {
            SpiderBoard b = sealedAs(ownerUid, message.random_id);
            if (b == null || b.kind == 0) {
                return;
            }
            if (b.set(b.kind, b.poll, b.tasks, b.author, true, message.date)) {
                save(b);
            }
            place(b, dialogId, message.id);
            fill(message, b, now);
            sealed.remove(message.random_id);
            originals.remove(message.random_id);
        }
    }

    /** SpiderRelay: the mailbox takes our message instead of Telegram. It keeps the number it has on this phone. */
    static void onTaken(int account, long randomId, long dialogId, TLRPC.Message message) {
        try {
            long ownerUid = SpiderKeys.uidOf(account);
            int now = now(ownerUid);
            synchronized (lock) {
                SpiderBoard b = sealedAs(ownerUid, randomId);
                if (b == null || b.kind == 0) {
                    return;
                }
                place(b, dialogId, message.id);
                if (b.kind != SpiderBoard.POLL || message.media instanceof TLRPC.TL_messageMediaPoll && ((TLRPC.TL_messageMediaPoll) message.media).poll.id == b.id) {
                    return;
                }
                fill(message, b, now);
            }
            ArrayList<TLRPC.Message> again = new ArrayList<>();
            again.add(message);
            MessagesStorage.getInstance(account).putMessages(again, false, true, false, 0, 0, 0);
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    // ---- letters ------------------------------------------------------------------------------------------------------

    /** SpiderRelay: somebody (this person on another phone, too) has done something with a poll or a checklist. */
    static void onLetter(long ownerUid, int account, long dialogId, SpiderRelayCodec.Item item) {
        SpiderBoard.Letter l = SpiderBoard.Letter.parse(item.envelope);
        if (l == null) {
            return; // of a newer build
        }
        int now = now(ownerUid);
        boolean admin = SpiderAuto.isChatAdmin(account, dialogId, item.userId);
        SpiderBoard b;
        synchronized (lock) {
            b = loadOrNew(ownerUid, dialogId, l.board);
            // Dates from the future are not believed, except for the difference between two clocks (and two taps in one second).
            if (!b.apply(l, item.userId, (int) Math.max(1, Math.min(item.date, now + 60)), admin)) {
                return;
            }
            save(b);
            if (b.kind == 0) {
                return; // the message itself has not come yet
            }
        }
        publish(account, b, now);
    }

    /** Something has changed: the message database and the screen get the new state. */
    private static void publish(int account, SpiderBoard b, int now) {
        if (b.kind == SpiderBoard.POLL) {
            SpiderRelay.apply(account, news(b, now).updates);
            return;
        }
        ArrayList<Place> all = new ArrayList<>();
        synchronized (lock) {
            for (Place p : places.values()) {
                if (p.of(b)) {
                    all.add(p);
                }
            }
        }
        for (Place p : all) {
            SpiderChanges.applyList(account, p.dialogId, p.msgId, m -> {
                synchronized (lock) {
                    fill(m, b, now);
                }
            });
        }
    }

    /** What the server would say about this poll now. */
    private static TLRPC.TL_updates news(SpiderBoard b, int now) {
        TL_update.TL_updateMessagePoll u = new TL_update.TL_updateMessagePoll();
        synchronized (lock) {
            u.poll_id = b.id;
            u.poll = b.pollNow(now);
            u.results = b.resultsNow(now);
        }
        TLRPC.TL_updates updates = new TLRPC.TL_updates();
        updates.updates.add(u);
        updates.date = now;
        return updates;
    }

    // ---- answers in place of the server ----------------------------------------------------------------------------------

    /** Caller holds the lock. */
    private static SpiderBoard at(long ownerUid, long dialogId, int msgId) {
        open();
        Place p = places.get(placeKey(ownerUid, dialogId, msgId));
        SpiderBoard b = p == null ? null : load(ownerUid, p.home, p.id);
        return b == null || b.kind == 0 ? null : b;
    }

    /** True if this message is a poll or checklist that came encrypted: Telegram has nothing to do with it. */
    public static boolean isOurs(MessageObject m) {
        if (m == null || m.messageOwner == null || !SpiderKeys.hasAny()) {
            return false;
        }
        TLRPC.MessageMedia media = MessageObject.getMedia(m.messageOwner);
        if (!(media instanceof TLRPC.TL_messageMediaPoll) && !(media instanceof TLRPC.TL_messageMediaToDo)) {
            return false;
        }
        synchronized (lock) {
            return at(SpiderKeys.uidOf(m.currentAccount), m.getDialogId(), m.getId()) != null;
        }
    }

    /**
     * SpiderForward: this poll once more, as a new message of this person. A finished one keeps its results, another one
     * starts from the beginning and ends when the first one does.
     */
    static PollSendParams again(MessageObject m, String caption, ArrayList<TLRPC.MessageEntity> entities) {
        TLRPC.TL_messageMediaPoll from = (TLRPC.TL_messageMediaPoll) MessageObject.getMedia(m.messageOwner);
        long ownerUid = SpiderKeys.uidOf(m.currentAccount);
        int now = now(ownerUid);
        ArrayList<Integer> correct = new ArrayList<>();
        TLRPC.TL_textWithEntities why = null;
        synchronized (lock) {
            SpiderBoard b = at(ownerUid, m.getDialogId(), m.getId());
            if (b != null && b.kind == SpiderBoard.POLL) {
                // The message shows these only to those who have answered.
                why = SpiderBoard.text(b.poll.solution, b.poll.solutionEntities);
                for (int i = 0; i < from.poll.answers.size(); i++) {
                    for (byte[] right : b.poll.correct) {
                        if (Arrays.equals(right, from.poll.answers.get(i).option)) {
                            correct.add(i);
                        }
                    }
                }
            }
        }
        SpiderBoard.Poll poll = SpiderBoard.Poll.of(from.poll, from.results, correct, why, SpiderBoard.text(caption, entities));
        if (poll.closePeriod != 0 && from.poll.close_date != 0) {
            poll.closePeriod = 0;
            poll.closeDate = from.poll.close_date;
        }
        SpiderBoard b = new SpiderBoard(ownerUid, m.getDialogId(), Utilities.random.nextLong());
        b.set(SpiderBoard.POLL, poll, null, ownerUid, true, now);
        TLRPC.TL_messageMediaPoll media = pollMedia(b, now);
        if (!poll.solution.isEmpty()) {
            media.results.solution = poll.solution;
            media.results.solution_entities = new ArrayList<>(poll.solutionEntities);
            media.results.flags |= 16;
        }
        return new PollSendParams(null, media, 0, poll.caption, poll.captionEntities, correct);
    }

    /** The same for a checklist: with everything that is in it and done by now. */
    static TLRPC.TL_messageMediaToDo again(TLRPC.TL_messageMediaToDo from) {
        SpiderBoard b = new SpiderBoard(0, 0, 0);
        b.set(SpiderBoard.LIST, null, SpiderBoard.Tasks.of(from.todo, from.completions), 0, true, 0);
        return b.listNow();
    }

    /**
     * SpiderServer: the answer (a TL_error if it cannot be done), or null if this is not about a poll or a checklist of an
     * encrypted chat and goes to Telegram. Network thread.
     */
    static TLObject answer(int account, TLObject request) {
        TLRPC.InputPeer peer;
        int msgId;
        if (request instanceof TLRPC.TL_messages_getPollResults) {
            peer = ((TLRPC.TL_messages_getPollResults) request).peer;
            msgId = ((TLRPC.TL_messages_getPollResults) request).msg_id;
        } else if (request instanceof TLRPC.TL_messages_sendVote) {
            peer = ((TLRPC.TL_messages_sendVote) request).peer;
            msgId = ((TLRPC.TL_messages_sendVote) request).msg_id;
        } else if (request instanceof TLRPC.TL_messages_getPollVotes) {
            peer = ((TLRPC.TL_messages_getPollVotes) request).peer;
            msgId = ((TLRPC.TL_messages_getPollVotes) request).id;
        } else if (request instanceof TLRPC.TL_messages_addPollAnswer) {
            peer = ((TLRPC.TL_messages_addPollAnswer) request).peer;
            msgId = ((TLRPC.TL_messages_addPollAnswer) request).msg_id;
        } else if (request instanceof TLRPC.TL_messages_deletePollAnswer) {
            peer = ((TLRPC.TL_messages_deletePollAnswer) request).peer;
            msgId = ((TLRPC.TL_messages_deletePollAnswer) request).msg_id;
        } else if (request instanceof TLRPC.TL_messages_toggleTodoCompleted) {
            peer = ((TLRPC.TL_messages_toggleTodoCompleted) request).peer;
            msgId = ((TLRPC.TL_messages_toggleTodoCompleted) request).msg_id;
        } else if (request instanceof TLRPC.TL_messages_appendTodoList) {
            peer = ((TLRPC.TL_messages_appendTodoList) request).peer;
            msgId = ((TLRPC.TL_messages_appendTodoList) request).msg_id;
        } else if (request instanceof TLRPC.TL_messages_editMessage && (((TLRPC.TL_messages_editMessage) request).flags & (32768 | 131072)) == 0) { // not a scheduled one or a quick reply
            peer = ((TLRPC.TL_messages_editMessage) request).peer;
            msgId = ((TLRPC.TL_messages_editMessage) request).id;
        } else {
            return null;
        }
        long ownerUid = SpiderKeys.uidOf(account);
        long dialogId = DialogObject.getPeerDialogId(peer);
        SpiderBoard b;
        synchronized (lock) {
            b = at(ownerUid, dialogId, msgId);
        }
        if (b == null) {
            // The message came encrypted, so Telegram cannot say anything about it (and need not hear of a vote).
            return !(request instanceof TLRPC.TL_messages_editMessage) && SpiderMarks.isEncrypted(ownerUid, dialogId, msgId) ? error("MESSAGE_ID_INVALID") : null;
        }
        int now = now(ownerUid);
        if (request instanceof TLRPC.TL_messages_getPollResults) {
            if (b.kind != SpiderBoard.POLL) {
                return error("MESSAGE_ID_INVALID");
            }
            synchronized (lock) {
                if (b.version(now) == ((TLRPC.TL_messages_getPollResults) request).poll_hash) {
                    return new TLRPC.TL_updates(); // the app asks every half a minute; it has this already
                }
            }
            return news(b, now);
        } else if (request instanceof TLRPC.TL_messages_getPollVotes) {
            return voters(account, b, (TLRPC.TL_messages_getPollVotes) request);
        }
        SpiderBoard.Letter l = letterOf(b, request);
        return l == null ? error("MESSAGE_NOT_MODIFIED") : act(account, b, l, now);
    }

    /** What this request does, as a letter for the others; null if nothing. */
    private static SpiderBoard.Letter letterOf(SpiderBoard b, TLObject request) {
        SpiderBoard.Letter l = null;
        if (request instanceof TLRPC.TL_messages_sendVote) {
            l = new SpiderBoard.Letter(SpiderBoard.Letter.VOTE, b.id);
            for (byte[] option : ((TLRPC.TL_messages_sendVote) request).options) {
                if (option != null && option.length != 0) {
                    l.options.add(option);
                }
            }
        } else if (request instanceof TLRPC.TL_messages_addPollAnswer) {
            TLRPC.PollAnswer a = ((TLRPC.TL_messages_addPollAnswer) request).answer;
            if (a == null || a.text == null || a.text.text == null || a.text.text.isEmpty()) {
                return null;
            }
            l = new SpiderBoard.Letter(SpiderBoard.Letter.ADD_OPTION, b.id);
            l.text = SpiderBoard.clean(a.text);
            synchronized (lock) {
                l.options.add(b.kind == SpiderBoard.POLL ? newOption(b) : new byte[]{1});
            }
        } else if (request instanceof TLRPC.TL_messages_deletePollAnswer) {
            byte[] option = ((TLRPC.TL_messages_deletePollAnswer) request).option;
            if (option == null || option.length == 0) {
                return null;
            }
            l = new SpiderBoard.Letter(SpiderBoard.Letter.DROP_OPTION, b.id);
            l.options.add(option);
        } else if (request instanceof TLRPC.TL_messages_toggleTodoCompleted) {
            l = new SpiderBoard.Letter(SpiderBoard.Letter.MARKS, b.id);
            l.done.addAll(((TLRPC.TL_messages_toggleTodoCompleted) request).completed);
            l.undone.addAll(((TLRPC.TL_messages_toggleTodoCompleted) request).incompleted);
        } else if (request instanceof TLRPC.TL_messages_appendTodoList) {
            l = new SpiderBoard.Letter(SpiderBoard.Letter.APPEND, b.id);
            synchronized (lock) {
                HashSet<Integer> taken = new HashSet<>(b.kind == SpiderBoard.LIST ? b.itemIds() : new ArrayList<>());
                for (TLRPC.TodoItem item : ((TLRPC.TL_messages_appendTodoList) request).list) {
                    if (item != null && item.title != null && item.title.text != null && !item.title.text.isEmpty()) {
                        l.items.add(SpiderBoard.item(newItemId(taken), SpiderBoard.clean(item.title)));
                    }
                }
            }
            if (l.items.isEmpty()) {
                return null;
            }
        } else if (request instanceof TLRPC.TL_messages_editMessage) {
            TLRPC.InputMedia media = ((TLRPC.TL_messages_editMessage) request).media;
            if (media instanceof TLRPC.TL_inputMediaPoll && ((TLRPC.TL_inputMediaPoll) media).poll != null && ((TLRPC.TL_inputMediaPoll) media).poll.closed) {
                l = new SpiderBoard.Letter(SpiderBoard.Letter.CLOSE, b.id);
            } else if (media instanceof TLRPC.TL_inputMediaTodo && b.kind == SpiderBoard.LIST) {
                l = edition(b, ((TLRPC.TL_inputMediaTodo) media).todo);
            }
        }
        return l;
    }

    /** One that no phone will choose at the same time; the app keeps a vote on its way by the first byte. */
    private static byte[] newOption(SpiderBoard b) {
        byte[] option = new byte[8];
        ArrayList<SpiderBoard.Option> there = b.options();
        for (int attempt = 0; attempt < 1000; attempt++) {
            Utilities.random.nextBytes(option);
            boolean alike = option[0] == 0;
            for (SpiderBoard.Option o : there) {
                alike |= o.option[0] == option[0];
            }
            if (!alike) {
                break;
            }
        }
        return option;
    }

    /** Two people may add something at the same moment, so the numbers are not simply the next ones. */
    private static int newItemId(HashSet<Integer> taken) {
        int id;
        do {
            id = 1000 + Utilities.random.nextInt((1 << 30) - 1000);
        } while (!taken.add(id));
        return id;
    }

    /** The whole list as its author has made it now; what is new in it gets numbers of its own. */
    private static SpiderBoard.Letter edition(SpiderBoard b, TLRPC.TodoList list) {
        SpiderBoard.Letter l = new SpiderBoard.Letter(SpiderBoard.Letter.EDITION, b.id);
        synchronized (lock) {
            SpiderBoard.Tasks before = b.tasksNow();
            SpiderBoard.Tasks after = SpiderBoard.Tasks.of(list, null);
            HashSet<Integer> taken = new HashSet<>(b.itemIds());
            HashSet<Integer> left = new HashSet<>();
            for (int i = 0; i < after.items.size(); i++) {
                TLRPC.TodoItem item = after.items.get(i);
                if (before.item(item.id) == null) {
                    after.items.set(i, item = SpiderBoard.item(newItemId(taken), item.title));
                }
                left.add(item.id);
            }
            if (after.items.isEmpty()) {
                return null;
            }
            after.nonce = b.tasks.nonce;
            l.tasks = after;
            HashSet<Integer> removed = new HashSet<>(b.removed());
            for (TLRPC.TodoItem item : before.items) {
                removed.add(item.id);
            }
            removed.removeAll(left);
            l.removed.addAll(removed);
        }
        return l;
    }

    /** Does it here and tells the others. */
    private static TLObject act(int account, SpiderBoard b, SpiderBoard.Letter l, int now) {
        long me = b.ownerUid;
        boolean admin = SpiderAuto.isChatAdmin(account, b.home, me);
        String refused;
        int when;
        synchronized (lock) {
            refused = b.refuses(l, me, admin, now);
            when = b.next(me, now);
        }
        byte[] envelope = l.pack();
        boolean tooLong = refused == null && envelope.length > SpiderRelayCodec.MAX_ENVELOPE;
        if (refused != null || tooLong || !SpiderRelay.postBoard(me, b.home, envelope, when)) {
            publish(account, b, now); // the screen may be older, or show the change already
            return refused != null ? error(refused) : blocked(tooLong ? "board_long" : "board_key");
        }
        synchronized (lock) {
            b.apply(l, me, when, admin);
            save(b);
        }
        if (b.kind == SpiderBoard.POLL) {
            return news(b, now);
        }
        publish(account, b, now);
        return new TLRPC.TL_updates();
    }

    /** Who has voted, for a poll that is not anonymous. */
    private static TLObject voters(int account, SpiderBoard b, TLRPC.TL_messages_getPollVotes r) {
        ArrayList<SpiderBoard.Voter> all;
        ArrayList<SpiderBoard.Option> options;
        synchronized (lock) {
            if (b.kind != SpiderBoard.POLL || !b.poll.has(SpiderBoard.Poll.PUBLIC)) {
                return error("BROADCAST_FORBIDDEN");
            }
            options = b.options();
            all = b.votersOf(r.option);
        }
        int from = 0;
        try {
            from = r.offset == null || r.offset.isEmpty() ? 0 : Math.max(0, Integer.parseInt(r.offset));
        } catch (NumberFormatException ignore) {
        }
        TLRPC.TL_messages_votesList out = new TLRPC.TL_messages_votesList();
        out.count = all.size();
        int to = Math.min(all.size(), from + Math.max(1, Math.min(100, r.limit)));
        MessagesController controller = MessagesController.getInstance(account);
        for (int i = from; i < to; i++) {
            SpiderBoard.Voter v = all.get(i);
            TLRPC.User user = controller.getUser(v.uid);
            if (user == null) {
                user = MessagesStorage.getInstance(account).getUserSync(v.uid);
            }
            if (user != null) {
                out.users.add(user);
            }
            TLRPC.MessagePeerVote vote;
            if (r.option != null) {
                vote = new TLRPC.TL_messagePeerVoteInputOption();
            } else if (v.picks.length == 1) {
                TLRPC.TL_messagePeerVote one = new TLRPC.TL_messagePeerVote();
                one.option = options.get(v.picks[0]).option;
                vote = one;
            } else {
                TLRPC.TL_messagePeerVoteMultiple many = new TLRPC.TL_messagePeerVoteMultiple();
                for (int pick : v.picks) {
                    many.options.add(options.get(pick).option);
                }
                vote = many;
            }
            vote.peer = SpiderExtras.peerOf(v.uid);
            vote.date = v.date;
            out.votes.add(vote);
        }
        if (to < all.size()) {
            out.next_offset = String.valueOf(to);
            out.flags |= 1;
        }
        return out;
    }

    private static TLRPC.TL_error blocked(String reason) {
        Spidergram.notifyBlocked(reason);
        return error("SPIDERGRAM_BLOCKED_" + reason);
    }

    private static TLRPC.TL_error error(String text) {
        TLRPC.TL_error e = new TLRPC.TL_error();
        e.code = 400;
        e.text = text;
        return e;
    }
}
