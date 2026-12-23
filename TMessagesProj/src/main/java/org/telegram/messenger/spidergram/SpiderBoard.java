/*
 * Spidergram: end-to-end encryption for chosen Telegram group chats.
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram;

import org.telegram.tgnet.SerializedData;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.Vector;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * One poll or checklist of an encrypted chat: what its message says, and what the people of the chat have done with it.
 * On Telegram such a message is ciphertext, so nobody there can count votes. Every phone counts them itself, from the
 * signed letters that come over the backup channel. Here are the rules; whatever order the letters come in, every
 * phone arrives at the same state. Nothing of Android in here, it is tested on a desktop JVM.
 *
 * <pre>
 * id     = the first 8 bytes of SHA-256("spidergram/board/1" || chat(8) || author(8) || kind(1) || content)
 * letter = version(1)=1 op(1) id(8) value
 * </pre>
 *
 * The id covers the author and the content (with a number of its own, the nonce): nobody else can send a message that
 * would pass for the same poll, and the author cannot put another text under the votes.
 */
final class SpiderBoard {

    static final int POLL = 1;
    static final int LIST = 2;
    /** Whose message it is cannot be said yet: only letters have come. */
    static final long UNKNOWN = Long.MIN_VALUE;

    static final int MAX_OPTIONS = 60;
    static final int MAX_ITEMS = 200;
    private static final int MAX_TEXT = 4096;
    private static final int MAX_VOTES_OF_ONE = 6;
    private static final int MAX_PEOPLE = 5000;
    private static final int VERSION = 1;
    private static final byte[] ID_LABEL = "spidergram/board/1".getBytes(StandardCharsets.US_ASCII);

    /** The account on this phone. */
    final long ownerUid;
    /** The chat whose key opens the message (a copy sent on into a chat without encryption belongs to it too). */
    final long home;
    final long id;

    /** POLL, LIST, or 0 as long as the message itself has not been read. */
    int kind;
    long author = UNKNOWN;
    /** Who manages the chat, as far as this phone knows now. */
    Admins admins;
    /** It was sent by the person of this account, from whatever device. */
    boolean mine;
    /** When the message was sent. */
    int date;
    Poll poll;
    Tasks tasks;

    interface Admins {
        boolean has(long uid);
    }

    SpiderBoard(long ownerUid, long home, long id) {
        this.ownerUid = ownerUid;
        this.home = home;
        this.id = id;
    }

    static long idOf(long wireChatId, long author, int kind, byte[] content) {
        byte[] h = SpiderControl.sha256(ID_LABEL, ByteBuffer.allocate(17).putLong(wireChatId).putLong(author).put((byte) kind).array(), content);
        long id = ByteBuffer.wrap(h).getLong();
        return id == 0 ? 1 : id;
    }

    // ---- what the message says --------------------------------------------------------------------------

    static final class Option {
        final byte[] option;
        final TLRPC.TL_textWithEntities text;
        /** Who has added it to a poll that lets everybody do that; 0 = it was there from the beginning. */
        final long by;
        final int date;

        Option(byte[] option, TLRPC.TL_textWithEntities text, long by, int date) {
            this.option = option;
            this.text = text;
            this.by = by;
            this.date = date;
        }
    }

    static final class Poll {
        static final int PUBLIC = 1;
        static final int MULTIPLE = 2;
        static final int QUIZ = 4;
        static final int OPEN = 8;
        static final int ONCE = 16;
        static final int SHUFFLE = 32;
        static final int HIDE = 64;
        /** It was finished already when it was sent (a copy of another one). */
        static final int CLOSED = 128;

        /** As it was read, with what a newer build may have added at the end. */
        private byte[] raw;
        long nonce;
        int flags;
        TLRPC.TL_textWithEntities question = new TLRPC.TL_textWithEntities();
        final ArrayList<Option> options = new ArrayList<>();
        final ArrayList<byte[]> correct = new ArrayList<>();
        String solution = "";
        ArrayList<TLRPC.MessageEntity> solutionEntities = new ArrayList<>();
        int closePeriod;
        int closeDate;
        /** Of a finished poll that was sent on: how many had voted for each option, and how many people in all. */
        int[] counts;
        int total;
        String caption = "";
        ArrayList<TLRPC.MessageEntity> captionEntities = new ArrayList<>();

        boolean has(int flag) {
            return (flags & flag) != 0;
        }

        byte[] pack() {
            if (raw != null) {
                return raw;
            }
            SerializedData out = new SerializedData();
            try {
                out.writeInt32(VERSION);
                out.writeInt64(nonce);
                out.writeInt32(flags);
                writeText(out, question);
                out.writeInt32(options.size());
                for (Option o : options) {
                    out.writeByteArray(o.option);
                    writeText(out, o.text);
                }
                out.writeInt32(correct.size());
                for (byte[] o : correct) {
                    out.writeByteArray(o);
                }
                writeText(out, text(solution, solutionEntities));
                out.writeInt32(closePeriod);
                out.writeInt32(closeDate);
                out.writeInt32(counts == null ? 0 : counts.length);
                for (int i = 0; counts != null && i < counts.length; i++) {
                    out.writeInt32(counts[i]);
                }
                out.writeInt32(total);
                writeText(out, text(caption, captionEntities));
                return out.toByteArray();
            } finally {
                out.cleanup();
            }
        }

        /** Null if it cannot be read (made by a newer build). */
        static Poll unpack(byte[] bytes) {
            SerializedData in = new SerializedData(bytes);
            try {
                if (in.readInt32(true) != VERSION) {
                    return null;
                }
                Poll p = new Poll();
                p.raw = bytes;
                p.nonce = in.readInt64(true);
                p.flags = in.readInt32(true);
                p.question = readText(in);
                int n = count(in, MAX_OPTIONS);
                for (int i = 0; i < n; i++) {
                    byte[] option = in.readByteArray(true);
                    TLRPC.TL_textWithEntities text = readText(in);
                    if (!isOption(option) || indexOf(p.options, option) >= 0) {
                        return null;
                    }
                    p.options.add(new Option(option, text, 0, 0));
                }
                n = count(in, MAX_OPTIONS);
                for (int i = 0; i < n; i++) {
                    p.correct.add(in.readByteArray(true));
                }
                TLRPC.TL_textWithEntities solution = readText(in);
                p.solution = solution.text;
                p.solutionEntities = solution.entities;
                p.closePeriod = Math.max(0, in.readInt32(true));
                p.closeDate = Math.max(0, in.readInt32(true));
                n = count(in, MAX_OPTIONS);
                int[] counts = new int[n];
                for (int i = 0; i < n; i++) {
                    counts[i] = Math.max(0, in.readInt32(true));
                }
                p.counts = n == p.options.size() && n != 0 ? counts : null;
                p.total = p.counts == null ? 0 : Math.max(0, in.readInt32(true));
                if (p.counts == null) {
                    in.readInt32(true);
                }
                TLRPC.TL_textWithEntities caption = readText(in);
                p.caption = caption.text;
                p.captionEntities = caption.entities;
                return p.options.isEmpty() && !p.has(OPEN) || p.question.text.isEmpty() ? null : p;
            } catch (RuntimeException e) {
                return null;
            } finally {
                in.cleanup();
            }
        }

        /** The poll as the app has it: a new one of this person, or one that is sent on. */
        static Poll of(TLRPC.Poll from, TLRPC.PollResults results, List<Integer> correct, TLRPC.TL_textWithEntities solution, TLRPC.TL_textWithEntities caption) {
            Poll p = new Poll();
            p.flags = (from.public_voters ? PUBLIC : 0) | (from.multiple_choice ? MULTIPLE : 0) | (from.quiz ? QUIZ : 0) | (from.open_answers ? OPEN : 0)
                    | (from.revoting_disabled ? ONCE : 0) | (from.shuffle_answers ? SHUFFLE : 0) | (from.hide_results_until_close ? HIDE : 0) | (from.closed ? CLOSED : 0);
            p.question = clean(from.question);
            for (int i = 0; i < from.answers.size() && i < MAX_OPTIONS; i++) {
                TLRPC.PollAnswer a = from.answers.get(i);
                byte[] option = isOption(a.option) && indexOf(p.options, a.option) < 0 ? a.option : new byte[]{(byte) (48 + i)};
                p.options.add(new Option(option, clean(a.text), 0, 0));
            }
            for (int i = 0; correct != null && i < correct.size(); i++) {
                int at = correct.get(i);
                if (at >= 0 && at < p.options.size()) {
                    p.correct.add(p.options.get(at).option);
                }
            }
            for (int i = 0; p.correct.isEmpty() && results != null && results.results != null && i < results.results.size(); i++) {
                TLRPC.PollAnswerVoters v = results.results.get(i);
                if (v.correct && indexOf(p.options, v.option) >= 0) {
                    p.correct.add(v.option);
                    if (p.correct.size() >= MAX_OPTIONS || !from.multiple_choice) {
                        break;
                    }
                }
            }
            TLRPC.TL_textWithEntities why = clean(solution != null && solution.text != null && !solution.text.isEmpty() ? solution
                    : results == null ? null : text(results.solution, results.solution_entities));
            p.solution = why.text;
            p.solutionEntities = why.entities;
            if (from.closed && results != null && results.results != null) {
                p.counts = new int[p.options.size()];
                for (TLRPC.PollAnswerVoters v : results.results) {
                    int at = indexOf(p.options, v.option);
                    if (at >= 0) {
                        p.counts[at] = Math.max(0, v.voters);
                    }
                }
                p.total = Math.max(0, results.total_voters);
            }
            if (!from.closed) {
                p.closePeriod = Math.max(0, from.close_period);
                p.closeDate = p.closePeriod != 0 ? 0 : Math.max(0, from.close_date);
            }
            TLRPC.TL_textWithEntities below = clean(caption);
            p.caption = below.text;
            p.captionEntities = below.entities;
            return p;
        }
    }

    /** A mark in a checklist. */
    static final class Done {
        final int id;
        final long by;
        final int date;

        Done(int id, long by, int date) {
            this.id = id;
            this.by = by;
            this.date = date;
        }
    }

    static final class Tasks {
        static final int APPEND = 1;
        static final int COMPLETE = 2;

        private byte[] raw;
        long nonce;
        int flags;
        TLRPC.TL_textWithEntities title = new TLRPC.TL_textWithEntities();
        final ArrayList<TLRPC.TodoItem> items = new ArrayList<>();
        /** Of a list that was sent on: what was done by then. */
        final ArrayList<Done> done = new ArrayList<>();

        boolean has(int flag) {
            return (flags & flag) != 0;
        }

        byte[] pack() {
            if (raw != null) {
                return raw;
            }
            SerializedData out = new SerializedData();
            try {
                out.writeInt32(VERSION);
                out.writeInt64(nonce);
                out.writeInt32(flags);
                writeText(out, title);
                out.writeInt32(items.size());
                for (TLRPC.TodoItem item : items) {
                    out.writeInt32(item.id);
                    writeText(out, item.title);
                }
                out.writeInt32(done.size());
                for (Done d : done) {
                    out.writeInt32(d.id);
                    out.writeInt64(d.by);
                    out.writeInt32(d.date);
                }
                return out.toByteArray();
            } finally {
                out.cleanup();
            }
        }

        /** Null if it cannot be read (made by a newer build). */
        static Tasks unpack(byte[] bytes) {
            SerializedData in = new SerializedData(bytes);
            try {
                if (in.readInt32(true) != VERSION) {
                    return null;
                }
                Tasks t = new Tasks();
                t.raw = bytes;
                t.nonce = in.readInt64(true);
                t.flags = in.readInt32(true);
                t.title = readText(in);
                int n = count(in, MAX_ITEMS);
                for (int i = 0; i < n; i++) {
                    TLRPC.TodoItem item = SpiderBoard.item(in.readInt32(true), readText(in));
                    if (t.item(item.id) != null) {
                        return null;
                    }
                    t.items.add(item);
                }
                n = count(in, MAX_ITEMS);
                for (int i = 0; i < n; i++) {
                    t.done.add(new Done(in.readInt32(true), in.readInt64(true), in.readInt32(true)));
                }
                return t.items.isEmpty() ? null : t;
            } catch (RuntimeException e) {
                return null;
            } finally {
                in.cleanup();
            }
        }

        TLRPC.TodoItem item(int id) {
            for (TLRPC.TodoItem item : items) {
                if (item.id == id) {
                    return item;
                }
            }
            return null;
        }

        static Tasks of(TLRPC.TodoList from, List<TLRPC.TodoCompletion> completions) {
            Tasks t = new Tasks();
            t.flags = (from.others_can_append ? APPEND : 0) | (from.others_can_complete ? COMPLETE : 0);
            t.title = clean(from.title);
            for (TLRPC.TodoItem item : from.list) {
                if (t.items.size() < MAX_ITEMS && t.item(item.id) == null) {
                    t.items.add(SpiderBoard.item(item.id, clean(item.title)));
                }
            }
            for (int i = 0; completions != null && i < completions.size(); i++) {
                TLRPC.TodoCompletion c = completions.get(i);
                if (t.item(c.id) != null && t.done.size() < MAX_ITEMS) {
                    t.done.add(new Done(c.id, idOf(c.completed_by), c.date));
                }
            }
            return t;
        }
    }

    /** The message has been read (or made on this phone). True if that is news. */
    boolean set(int kind, Poll poll, Tasks tasks, long author, boolean mine, int date) {
        byte[] before = content();
        mine |= this.mine && this.author == author;
        boolean same = this.kind == kind && this.author == author && this.mine == mine && this.date == date;
        this.kind = kind;
        this.poll = kind == POLL ? poll : null;
        this.tasks = kind == LIST ? tasks : null;
        this.author = author;
        this.mine = mine;
        this.date = date;
        return !same || !Arrays.equals(before, content());
    }

    byte[] content() {
        return kind == POLL ? poll.pack() : kind == LIST ? tasks.pack() : new byte[0];
    }

    // ---- letters -------------------------------------------------------------------------------------------

    /** What somebody has done with it, as it travels over the backup channel. */
    static final class Letter {
        /** All the options this person votes for from now on, none = the vote is taken back. */
        static final int VOTE = 1;
        static final int CLOSE = 2;
        static final int ADD_OPTION = 3;
        static final int DROP_OPTION = 4;
        static final int MARKS = 5;
        static final int APPEND = 6;
        /** The author has changed the list: this is all of it now, and these of its items were taken out. */
        static final int EDITION = 7;

        final int op;
        final long board;
        final ArrayList<byte[]> options = new ArrayList<>();
        TLRPC.TL_textWithEntities text;
        final ArrayList<Integer> done = new ArrayList<>();
        final ArrayList<Integer> undone = new ArrayList<>();
        final ArrayList<TLRPC.TodoItem> items = new ArrayList<>();
        Tasks tasks;
        final ArrayList<Integer> removed = new ArrayList<>();

        Letter(int op, long board) {
            this.op = op;
            this.board = board;
        }

        byte[] pack() {
            SerializedData out = new SerializedData();
            try {
                if (op == VOTE || op == DROP_OPTION || op == ADD_OPTION) {
                    out.writeInt32(options.size());
                    for (byte[] o : options) {
                        out.writeByteArray(o);
                    }
                    if (op == ADD_OPTION) {
                        writeText(out, text);
                    }
                } else if (op == MARKS) {
                    writeInts(out, done);
                    writeInts(out, undone);
                } else if (op == APPEND) {
                    out.writeInt32(items.size());
                    for (TLRPC.TodoItem item : items) {
                        out.writeInt32(item.id);
                        writeText(out, item.title);
                    }
                } else if (op == EDITION) {
                    out.writeByteArray(tasks.pack());
                    writeInts(out, removed);
                }
                byte[] value = out.toByteArray();
                return ByteBuffer.allocate(10 + value.length).put((byte) VERSION).put((byte) op).putLong(board).put(value).array();
            } finally {
                out.cleanup();
            }
        }

        /** Null if it is malformed or says something this build does not know. */
        static Letter parse(byte[] envelope) {
            if (envelope == null || envelope.length < 10 || envelope[0] != VERSION) {
                return null;
            }
            ByteBuffer head = ByteBuffer.wrap(envelope);
            head.get();
            Letter l = new Letter(head.get() & 0xff, head.getLong());
            SerializedData in = new SerializedData(SpiderCodec.slice(envelope, 10, envelope.length - 10));
            try {
                if (l.op == VOTE || l.op == DROP_OPTION || l.op == ADD_OPTION) {
                    int n = count(in, MAX_OPTIONS);
                    for (int i = 0; i < n; i++) {
                        byte[] option = in.readByteArray(true);
                        if (!isOption(option)) {
                            return null;
                        }
                        l.options.add(option);
                    }
                    if (l.op == ADD_OPTION) {
                        l.text = readText(in);
                    }
                    return l.op == VOTE || n == 1 && (l.op == DROP_OPTION || !l.text.text.isEmpty()) ? l : null;
                } else if (l.op == MARKS) {
                    readInts(in, l.done);
                    readInts(in, l.undone);
                    return l;
                } else if (l.op == APPEND) {
                    int n = count(in, MAX_ITEMS);
                    for (int i = 0; i < n; i++) {
                        TLRPC.TodoItem item = item(in.readInt32(true), readText(in));
                        if (!item.title.text.isEmpty()) {
                            l.items.add(item);
                        }
                    }
                    return l;
                } else if (l.op == EDITION) {
                    l.tasks = Tasks.unpack(in.readByteArray(true));
                    readInts(in, l.removed);
                    return l.tasks == null ? null : l;
                }
                return l.op == CLOSE ? l : null;
            } catch (RuntimeException e) {
                return null;
            } finally {
                in.cleanup();
            }
        }
    }

    // ---- what people have done ------------------------------------------------------------------------------

    /** Who did something and when; admin = this person managed the chat when the letter came. */
    private static class Act {
        final long by;
        final int date;
        final boolean admin;

        Act(long by, int date, boolean admin) {
            this.by = by;
            this.date = date;
            this.admin = admin;
        }
    }

    private static final class Vote {
        final int date;
        final ArrayList<byte[]> options;

        Vote(int date, ArrayList<byte[]> options) {
            this.date = date;
            this.options = options;
        }
    }

    private static final class Item extends Act {
        final TLRPC.TodoItem item;

        Item(TLRPC.TodoItem item, long by, int date, boolean admin) {
            super(by, date, admin);
            this.item = item;
        }
    }

    private static final class Mark extends Act {
        final boolean done;

        Mark(boolean done, long by, int date, boolean admin) {
            super(by, date, admin);
            this.done = done;
        }
    }

    private static final class Edition extends Act {
        final Tasks tasks;
        final HashSet<Integer> removed;

        Edition(Tasks tasks, HashSet<Integer> removed, long by, int date, boolean admin) {
            super(by, date, admin);
            this.tasks = tasks;
            this.removed = removed;
        }
    }

    /** By person, the oldest first: the first one and the last few, so that what came after the end can be left out. */
    private final TreeMap<Long, ArrayList<Vote>> votes = new TreeMap<>();
    private final TreeMap<Long, Act> closes = new TreeMap<>();
    private final TreeMap<String, Option> added = new TreeMap<>();
    private final TreeMap<String, TreeMap<Long, Act>> dropped = new TreeMap<>();
    private final TreeMap<Integer, Item> appended = new TreeMap<>();
    private final TreeMap<Integer, TreeMap<Long, Mark>> marks = new TreeMap<>();
    private final TreeMap<Long, Edition> editions = new TreeMap<>();

    /**
     * Somebody did something: from a letter, or on this phone. Whether they may is decided when the state is asked
     * for, because the letter can come before the message. False if nothing has changed.
     */
    boolean apply(Letter l, long by, int when, boolean admin) {
        if (by <= 0 || l.board != id) {
            return false;
        }
        switch (l.op) {
            case Letter.VOTE: {
                ArrayList<Vote> list = votes.get(by);
                if (list == null) {
                    if (votes.size() >= MAX_PEOPLE) {
                        return false;
                    }
                    votes.put(by, list = new ArrayList<>());
                }
                int at = list.size();
                while (at > 0 && list.get(at - 1).date > when) {
                    at--;
                }
                if (at > 0 && list.get(at - 1).date == when && same(list.get(at - 1).options, l.options)) {
                    return false;
                }
                list.add(at, new Vote(when, new ArrayList<>(l.options)));
                if (list.size() > MAX_VOTES_OF_ONE) {
                    list.remove(1);
                }
                return true;
            }
            case Letter.CLOSE: {
                Act before = closes.get(by);
                if (before != null && before.date <= when) {
                    return false;
                }
                closes.put(by, new Act(by, when, admin));
                return true;
            }
            case Letter.ADD_OPTION: {
                String key = SpiderControl.toHex(l.options.get(0));
                if (added.containsKey(key) || added.size() >= MAX_OPTIONS * 2) {
                    return false;
                }
                added.put(key, new Option(l.options.get(0), l.text, by, when));
                return true;
            }
            case Letter.DROP_OPTION: {
                String key = SpiderControl.toHex(l.options.get(0));
                TreeMap<Long, Act> acts = dropped.get(key);
                if (acts == null) {
                    if (dropped.size() >= MAX_OPTIONS * 2) {
                        return false;
                    }
                    dropped.put(key, acts = new TreeMap<>());
                }
                return acts.put(by, new Act(by, when, admin)) == null;
            }
            case Letter.MARKS: {
                boolean changed = false;
                for (int i = 0; i < l.done.size() + l.undone.size(); i++) {
                    boolean done = i < l.done.size();
                    int item = done ? l.done.get(i) : l.undone.get(i - l.done.size());
                    TreeMap<Long, Mark> all = marks.get(item);
                    if (all == null) {
                        if (marks.size() >= MAX_ITEMS * 2) {
                            continue;
                        }
                        marks.put(item, all = new TreeMap<>());
                    }
                    Mark before = all.get(by);
                    if (before == null || before.date <= when && (before.done != done || before.date != when)) {
                        all.put(by, new Mark(done, by, when, admin));
                        changed = true;
                    }
                }
                return changed;
            }
            case Letter.APPEND: {
                boolean changed = false;
                for (TLRPC.TodoItem item : l.items) {
                    if (!appended.containsKey(item.id) && appended.size() < MAX_ITEMS * 2) {
                        appended.put(item.id, new Item(item, by, when, admin));
                        changed = true;
                    }
                }
                return changed;
            }
            case Letter.EDITION: {
                Edition before = editions.get(by);
                if (before != null && before.date > when) {
                    return false;
                }
                editions.put(by, new Edition(l.tasks, new HashSet<>(l.removed), by, when, admin));
                return true;
            }
        }
        return false;
    }

    /** The moment to put into the next letter of this person: after everything they have done before, whatever the clock says. */
    int next(long by, int now) {
        int last = 0;
        ArrayList<Vote> own = votes.get(by);
        if (own != null && !own.isEmpty()) {
            last = own.get(own.size() - 1).date;
        }
        for (TreeMap<Long, Mark> all : marks.values()) {
            Mark m = all.get(by);
            last = m == null ? last : Math.max(last, m.date);
        }
        Edition e = editions.get(by);
        return Math.max(now, 1 + (e == null ? last : Math.max(last, e.date)));
    }

    /** The author; for what was sent in the name of the chat, everybody who manages it. */
    private boolean byAuthor(long by, boolean admin) {
        return author != UNKNOWN && (by == author || author <= 0 && (admin || admins != null && admins.has(by)));
    }

    // ---- polls ----------------------------------------------------------------------------------------------------

    /** The time that was set for its end when it was made, 0 if none. */
    private int deadline() {
        return poll.closeDate != 0 ? poll.closeDate : poll.closePeriod != 0 && date != 0 ? date + poll.closePeriod : 0;
    }

    /** Votes after this moment do not count; 0 = there is no end yet. */
    private int end() {
        int end = poll.has(Poll.CLOSED) ? 1 : deadline();
        for (Act a : closes.values()) {
            if (byAuthor(a.by, a.admin) && (end == 0 || a.date < end)) {
                end = Math.max(1, a.date);
            }
        }
        return end;
    }

    boolean closed(int now) {
        if (poll.has(Poll.CLOSED) || deadline() != 0 && now >= deadline()) {
            return true;
        }
        for (Act a : closes.values()) {
            if (byAuthor(a.by, a.admin)) {
                return true; // whatever the clocks say
            }
        }
        return false;
    }

    /** The options there are now: those of the message, then those people have added. */
    ArrayList<Option> options() {
        ArrayList<Option> out = new ArrayList<>(poll.options);
        if (!poll.has(Poll.OPEN)) {
            return out;
        }
        int end = end();
        ArrayList<Option> more = new ArrayList<>();
        for (Map.Entry<String, Option> e : added.entrySet()) {
            Option o = e.getValue();
            if ((end == 0 || o.date <= end) && indexOf(poll.options, o.option) < 0 && !isDropped(e.getKey(), o)) {
                more.add(o);
            }
        }
        Collections.sort(more, (a, b) -> a.date != b.date ? Integer.compare(a.date, b.date) : Long.compare(a.by, b.by)); // equal ones stay in the order of their ids
        for (Option o : more) {
            if (out.size() < MAX_OPTIONS) {
                out.add(o);
            }
        }
        return out;
    }

    private boolean isDropped(String key, Option o) {
        TreeMap<Long, Act> acts = dropped.get(key);
        if (acts != null) {
            for (Act a : acts.values()) {
                if (a.by == o.by || byAuthor(a.by, a.admin)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Which options (their places in the list) this person has voted for; empty if none. */
    private int[] picks(ArrayList<Vote> all, ArrayList<Option> options, int end, int[] when) {
        Vote counts = null;
        boolean once = poll.has(Poll.QUIZ) || poll.has(Poll.ONCE);
        for (int i = 0; all != null && i < all.size(); i++) {
            Vote v = all.get(i);
            if (end != 0 && v.date > end) {
                break;
            }
            if (once && v.options.isEmpty()) {
                continue;
            }
            counts = v;
            if (once) {
                break;
            }
        }
        int[] out = new int[counts == null ? 0 : counts.options.size()];
        int n = 0;
        for (int i = 0; i < out.length && (n == 0 || poll.has(Poll.MULTIPLE)); i++) {
            int at = indexOf(options, counts.options.get(i));
            boolean twice = false;
            for (int j = 0; j < n; j++) {
                twice |= out[j] == at;
            }
            if (at >= 0 && !twice) {
                out[n++] = at;
            }
        }
        if (when != null && counts != null) {
            when[0] = counts.date;
        }
        return Arrays.copyOf(out, n);
    }

    boolean voted(long uid) {
        return picks(votes.get(uid), options(), end(), null).length > 0;
    }

    static final class Voter {
        final long uid;
        final int date;
        final int[] picks;

        Voter(long uid, int date, int[] picks) {
            this.uid = uid;
            this.date = date;
            this.picks = picks;
        }
    }

    /** Everybody whose vote counts, the newest first. */
    private ArrayList<Voter> voters(ArrayList<Option> options) {
        int end = end();
        int[] when = new int[1];
        ArrayList<Voter> out = new ArrayList<>();
        for (Map.Entry<Long, ArrayList<Vote>> e : votes.entrySet()) {
            int[] picks = picks(e.getValue(), options, end, when);
            if (picks.length > 0) {
                out.add(new Voter(e.getKey(), when[0], picks));
            }
        }
        Collections.sort(out, (a, b) -> Integer.compare(b.date, a.date));
        return out;
    }

    /** Those who have voted for this option (null = for any), the newest first. */
    ArrayList<Voter> votersOf(byte[] option) {
        ArrayList<Option> options = options();
        ArrayList<Voter> all = voters(options);
        if (option == null) {
            return all;
        }
        int at = indexOf(options, option);
        ArrayList<Voter> out = new ArrayList<>();
        for (Voter v : all) {
            for (int pick : v.picks) {
                if (pick == at) {
                    out.add(v);
                }
            }
        }
        return out;
    }

    /** Another number whenever there is something new to show. */
    long version(int now) {
        return ByteBuffer.wrap(SpiderControl.sha256(save(), new byte[]{(byte) (closed(now) ? 1 : 0)})).getLong();
    }

    /** The poll as Telegram would send it to this person now. */
    TLRPC.TL_poll pollNow(int now) {
        TLRPC.TL_poll p = new TLRPC.TL_poll();
        p.id = id;
        p.hash = version(now);
        p.closed = closed(now);
        p.public_voters = poll.has(Poll.PUBLIC);
        p.multiple_choice = poll.has(Poll.MULTIPLE);
        p.quiz = poll.has(Poll.QUIZ);
        p.open_answers = poll.has(Poll.OPEN);
        p.revoting_disabled = poll.has(Poll.ONCE);
        p.shuffle_answers = poll.has(Poll.SHUFFLE);
        p.hide_results_until_close = poll.has(Poll.HIDE);
        p.creator = mine;
        p.question = clean(poll.question);
        for (Option o : options()) {
            TLRPC.TL_pollAnswer a = new TLRPC.TL_pollAnswer();
            a.option = o.option;
            a.text = clean(o.text);
            if (o.by != 0) {
                a.added_by = peer(o.by);
                a.date = o.date;
                a.flags |= 2;
            }
            p.answers.add(a);
        }
        if (poll.closePeriod != 0) {
            p.close_period = poll.closePeriod;
            p.flags |= 16;
        }
        if (deadline() != 0) {
            p.close_date = deadline();
            p.flags |= 32;
        }
        return p;
    }

    private static final int RECENT = 3;

    /** The results as Telegram would send them to this person now. */
    TLRPC.TL_pollResults resultsNow(int now) {
        ArrayList<Option> options = options();
        ArrayList<Voter> people = voters(options);
        boolean closed = closed(now);
        boolean open = poll.has(Poll.PUBLIC);
        boolean hidden = poll.has(Poll.HIDE) && !closed && !mine;
        boolean voted = false;
        TLRPC.TL_pollResults r = new TLRPC.TL_pollResults();
        for (int i = 0; i < options.size(); i++) {
            TLRPC.TL_pollAnswerVoters a = new TLRPC.TL_pollAnswerVoters();
            a.option = options.get(i).option;
            ArrayList<TLRPC.Peer> recent = new ArrayList<>();
            int count = poll.counts != null && i < poll.counts.length ? poll.counts[i] : 0;
            for (Voter v : people) {
                for (int pick : v.picks) {
                    if (pick != i) {
                        continue;
                    }
                    count++;
                    if (open && recent.size() < RECENT) {
                        recent.add(peer(v.uid));
                    }
                    if (v.uid == ownerUid) {
                        a.chosen = true;
                        voted = true;
                    }
                }
            }
            if (!hidden) {
                a.voters = count;
                a.recent_voters = recent;
                a.flags |= 4;
            }
            r.results.add(a);
        }
        r.flags |= 2;
        r.total_voters = poll.total + people.size();
        r.flags |= 4;
        if (open) {
            for (int i = 0; !hidden && i < people.size() && i < RECENT; i++) {
                r.recent_voters.add(peer(people.get(i).uid));
            }
            r.flags |= 8;
        }
        if (closed || voted) {
            for (TLRPC.PollAnswerVoters a : r.results) {
                for (byte[] right : poll.correct) {
                    a.correct |= Arrays.equals(right, a.option);
                }
            }
            if (!poll.solution.isEmpty()) {
                r.solution = poll.solution;
                r.solution_entities = new ArrayList<>(poll.solutionEntities);
                r.flags |= 16;
            }
        }
        return r;
    }

    // ---- checklists --------------------------------------------------------------------------------------------------

    /** What the author has made of it last, null if it is still as in the message. */
    private Edition edition() {
        Edition last = null;
        for (Edition e : editions.values()) {
            if (byAuthor(e.by, e.admin) && (last == null || e.date > last.date)) {
                last = e;
            }
        }
        return last;
    }

    int edited() {
        Edition e = edition();
        return e == null ? 0 : e.date;
    }

    /** The list there is now, with the marks. */
    Tasks tasksNow() {
        Edition edition = edition();
        Tasks from = edition == null ? tasks : edition.tasks;
        Tasks out = new Tasks();
        out.nonce = tasks.nonce;
        out.flags = from.flags;
        out.title = clean(from.title);
        for (TLRPC.TodoItem item : from.items) {
            out.items.add(item(item.id, clean(item.title)));
        }
        ArrayList<Item> more = new ArrayList<>();
        for (Item item : appended.values()) {
            boolean may = byAuthor(item.by, item.admin) || from.has(Tasks.APPEND) && from.has(Tasks.COMPLETE);
            if (may && from.item(item.item.id) == null && (edition == null || !edition.removed.contains(item.item.id))) {
                more.add(item);
            }
        }
        Collections.sort(more, (a, b) -> a.date != b.date ? Integer.compare(a.date, b.date) : Long.compare(a.by, b.by));
        for (Item item : more) {
            if (out.items.size() < MAX_ITEMS) {
                out.items.add(item(item.item.id, clean(item.item.title)));
            }
        }
        for (TLRPC.TodoItem item : out.items) {
            Mark last = null;
            for (Done d : tasks.done) {
                if (d.id == item.id) {
                    last = new Mark(true, d.by, d.date, false);
                }
            }
            TreeMap<Long, Mark> all = marks.get(item.id);
            if (all != null) {
                for (Mark m : all.values()) {
                    if ((from.has(Tasks.COMPLETE) || byAuthor(m.by, m.admin)) && (last == null || m.date >= last.date)) {
                        last = m;
                    }
                }
            }
            if (last != null && last.done) {
                out.done.add(new Done(item.id, last.by, last.date));
            }
        }
        return out;
    }

    /** The checklist as Telegram would send it now. */
    TLRPC.TL_messageMediaToDo listNow() {
        Tasks now = tasksNow();
        TLRPC.TL_messageMediaToDo media = new TLRPC.TL_messageMediaToDo();
        media.todo = new TLRPC.TodoList();
        media.todo.others_can_append = now.has(Tasks.APPEND);
        media.todo.others_can_complete = now.has(Tasks.COMPLETE);
        media.todo.title = now.title;
        media.todo.list.addAll(now.items);
        for (Done d : now.done) {
            TLRPC.TL_todoCompletion c = new TLRPC.TL_todoCompletion();
            c.id = d.id;
            c.completed_by = peer(d.by);
            c.date = d.date;
            media.completions.add(c);
        }
        media.flags = media.completions.isEmpty() ? 0 : 1;
        return media;
    }

    // ---- may this be done? ----------------------------------------------------------------------------------------

    /** Null if this person may do this now, otherwise what Telegram would answer. */
    String refuses(Letter l, long by, boolean admin, int now) {
        if (kind == 0 || (kind == LIST) != (l.op == Letter.MARKS || l.op == Letter.APPEND || l.op == Letter.EDITION)) {
            return "MESSAGE_ID_INVALID";
        }
        if (kind == POLL) {
            if (closed(now)) {
                return "MESSAGE_POLL_CLOSED";
            }
            if (l.op == Letter.VOTE) {
                if ((poll.has(Poll.QUIZ) || poll.has(Poll.ONCE)) && (l.options.isEmpty() || voted(by))) {
                    return "REVOTE_NOT_ALLOWED";
                }
                ArrayList<Option> options = options();
                for (byte[] option : l.options) {
                    if (indexOf(options, option) < 0) {
                        return "OPTION_INVALID";
                    }
                }
                return l.options.size() > 1 && !poll.has(Poll.MULTIPLE) ? "OPTIONS_TOO_MUCH" : null;
            } else if (l.op == Letter.CLOSE) {
                return byAuthor(by, admin) ? null : "MESSAGE_AUTHOR_REQUIRED";
            } else if (l.op == Letter.ADD_OPTION) {
                return !poll.has(Poll.OPEN) ? "MESSAGE_AUTHOR_REQUIRED" : options().size() >= MAX_OPTIONS ? "OPTIONS_TOO_MUCH" : null;
            }
            Option o = added.get(SpiderControl.toHex(l.options.get(0)));
            return o != null && (o.by == by || byAuthor(by, admin)) ? null : "OPTION_INVALID";
        }
        Edition edition = edition();
        Tasks from = edition == null ? tasks : edition.tasks;
        if (byAuthor(by, admin)) {
            return null;
        }
        if (l.op == Letter.MARKS) {
            return from.has(Tasks.COMPLETE) ? null : "MESSAGE_AUTHOR_REQUIRED";
        }
        return l.op == Letter.APPEND && from.has(Tasks.COMPLETE) && from.has(Tasks.APPEND) ? null : "MESSAGE_AUTHOR_REQUIRED";
    }

    /** Every number that has ever stood for something in this list. */
    ArrayList<Integer> itemIds() {
        HashSet<Integer> ids = new HashSet<>(appended.keySet());
        ids.addAll(marks.keySet());
        for (TLRPC.TodoItem item : tasks.items) {
            ids.add(item.id);
        }
        for (Edition e : editions.values()) {
            ids.addAll(e.removed);
            for (TLRPC.TodoItem item : e.tasks.items) {
                ids.add(item.id);
            }
        }
        return new ArrayList<>(ids);
    }

    /** What the author has taken out of the list so far. */
    ArrayList<Integer> removed() {
        Edition e = edition();
        return e == null ? new ArrayList<>() : new ArrayList<>(e.removed);
    }

    // ---- kept between runs of the app ----------------------------------------------------------------------------

    byte[] save() {
        SerializedData out = new SerializedData();
        try {
            out.writeInt32(VERSION);
            out.writeInt32(kind);
            out.writeInt64(author);
            out.writeInt32(mine ? 1 : 0);
            out.writeInt32(date);
            out.writeByteArray(content());
            out.writeInt32(votes.size());
            for (Map.Entry<Long, ArrayList<Vote>> e : votes.entrySet()) {
                out.writeInt64(e.getKey());
                out.writeInt32(e.getValue().size());
                for (Vote v : e.getValue()) {
                    out.writeInt32(v.date);
                    out.writeInt32(v.options.size());
                    for (byte[] o : v.options) {
                        out.writeByteArray(o);
                    }
                }
            }
            out.writeInt32(closes.size());
            for (Act a : closes.values()) {
                write(out, a);
            }
            out.writeInt32(added.size());
            for (Option o : added.values()) {
                out.writeByteArray(o.option);
                writeText(out, o.text);
                out.writeInt64(o.by);
                out.writeInt32(o.date);
            }
            out.writeInt32(dropped.size());
            for (Map.Entry<String, TreeMap<Long, Act>> e : dropped.entrySet()) {
                out.writeString(e.getKey());
                out.writeInt32(e.getValue().size());
                for (Act a : e.getValue().values()) {
                    write(out, a);
                }
            }
            out.writeInt32(appended.size());
            for (Item i : appended.values()) {
                write(out, i);
                out.writeInt32(i.item.id);
                writeText(out, i.item.title);
            }
            out.writeInt32(marks.size());
            for (Map.Entry<Integer, TreeMap<Long, Mark>> e : marks.entrySet()) {
                out.writeInt32(e.getKey());
                out.writeInt32(e.getValue().size());
                for (Mark m : e.getValue().values()) {
                    write(out, m);
                    out.writeInt32(m.done ? 1 : 0);
                }
            }
            out.writeInt32(editions.size());
            for (Edition e : editions.values()) {
                write(out, e);
                out.writeByteArray(e.tasks.pack());
                writeInts(out, new ArrayList<>(e.removed));
            }
            return out.toByteArray();
        } finally {
            out.cleanup();
        }
    }

    /** Null if it cannot be read. */
    static SpiderBoard restore(long ownerUid, long home, long id, byte[] bytes) {
        SerializedData in = new SerializedData(bytes);
        try {
            if (in.readInt32(true) != VERSION) {
                return null;
            }
            SpiderBoard b = new SpiderBoard(ownerUid, home, id);
            b.kind = in.readInt32(true);
            b.author = in.readInt64(true);
            b.mine = in.readInt32(true) != 0;
            b.date = in.readInt32(true);
            byte[] content = in.readByteArray(true);
            b.poll = b.kind == POLL ? Poll.unpack(content) : null;
            b.tasks = b.kind == LIST ? Tasks.unpack(content) : null;
            if (b.kind != 0 && b.poll == null && b.tasks == null) {
                return null;
            }
            for (int n = in.readInt32(true); n > 0; n--) {
                long uid = in.readInt64(true);
                ArrayList<Vote> list = new ArrayList<>();
                for (int k = in.readInt32(true); k > 0; k--) {
                    int date = in.readInt32(true);
                    ArrayList<byte[]> options = new ArrayList<>();
                    for (int o = in.readInt32(true); o > 0; o--) {
                        options.add(in.readByteArray(true));
                    }
                    list.add(new Vote(date, options));
                }
                b.votes.put(uid, list);
            }
            for (int n = in.readInt32(true); n > 0; n--) {
                Act a = readAct(in);
                b.closes.put(a.by, a);
            }
            for (int n = in.readInt32(true); n > 0; n--) {
                byte[] option = in.readByteArray(true);
                TLRPC.TL_textWithEntities text = readText(in);
                long by = in.readInt64(true);
                b.added.put(SpiderControl.toHex(option), new Option(option, text, by, in.readInt32(true)));
            }
            for (int n = in.readInt32(true); n > 0; n--) {
                TreeMap<Long, Act> acts = new TreeMap<>();
                b.dropped.put(in.readString(true), acts);
                for (int k = in.readInt32(true); k > 0; k--) {
                    Act a = readAct(in);
                    acts.put(a.by, a);
                }
            }
            for (int n = in.readInt32(true); n > 0; n--) {
                Act a = readAct(in);
                TLRPC.TodoItem item = item(in.readInt32(true), readText(in));
                b.appended.put(item.id, new Item(item, a.by, a.date, a.admin));
            }
            for (int n = in.readInt32(true); n > 0; n--) {
                TreeMap<Long, Mark> all = new TreeMap<>();
                b.marks.put(in.readInt32(true), all);
                for (int k = in.readInt32(true); k > 0; k--) {
                    Act a = readAct(in);
                    all.put(a.by, new Mark(in.readInt32(true) != 0, a.by, a.date, a.admin));
                }
            }
            for (int n = in.readInt32(true); n > 0; n--) {
                Act a = readAct(in);
                Tasks tasks = Tasks.unpack(in.readByteArray(true));
                ArrayList<Integer> removed = new ArrayList<>();
                readInts(in, removed);
                if (tasks == null) {
                    continue;
                }
                b.editions.put(a.by, new Edition(tasks, new HashSet<>(removed), a.by, a.date, a.admin));
            }
            return b;
        } catch (RuntimeException e) {
            return null;
        } finally {
            in.cleanup();
        }
    }

    // ---- bytes -------------------------------------------------------------------------------------------------------

    private static void write(SerializedData out, Act a) {
        out.writeInt64(a.by);
        out.writeInt32(a.date);
        out.writeInt32(a.admin ? 1 : 0);
    }

    private static Act readAct(SerializedData in) {
        return new Act(in.readInt64(true), in.readInt32(true), in.readInt32(true) != 0);
    }

    private static void writeText(SerializedData out, TLRPC.TL_textWithEntities t) {
        TLRPC.TL_textWithEntities clean = clean(t);
        out.writeString(clean.text);
        Vector.serialize(out, clean.entities);
    }

    private static TLRPC.TL_textWithEntities readText(SerializedData in) {
        String text = in.readString(true);
        return clean(text(text, Vector.deserialize(in, TLRPC.MessageEntity::TLdeserialize, true)));
    }

    private static void writeInts(SerializedData out, List<Integer> list) {
        out.writeInt32(list.size());
        for (int i : list) {
            out.writeInt32(i);
        }
    }

    private static void readInts(SerializedData in, List<Integer> list) {
        for (int n = count(in, MAX_ITEMS * 4); n > 0; n--) {
            list.add(in.readInt32(true));
        }
    }

    private static int count(SerializedData in, int max) {
        int n = in.readInt32(true);
        if (n < 0 || n > max) {
            throw new IllegalArgumentException("count " + n);
        }
        return n;
    }

    static TLRPC.TL_textWithEntities text(String text, ArrayList<TLRPC.MessageEntity> entities) {
        TLRPC.TL_textWithEntities t = new TLRPC.TL_textWithEntities();
        t.text = text == null ? "" : text;
        t.entities = entities == null ? new ArrayList<>() : entities;
        return t;
    }

    /** A copy: the app changes what it is given. */
    static TLRPC.TL_textWithEntities clean(TLRPC.TL_textWithEntities t) {
        String text = t == null || t.text == null ? "" : t.text.length() > MAX_TEXT ? t.text.substring(0, MAX_TEXT) : t.text;
        return text(text, SpiderExtras.cleanEntities(t == null ? null : t.entities, text));
    }

    static TLRPC.TodoItem item(int id, TLRPC.TL_textWithEntities title) {
        TLRPC.TodoItem item = new TLRPC.TodoItem();
        item.id = id;
        item.title = title;
        return item;
    }

    private static boolean isOption(byte[] option) {
        return option != null && option.length > 0 && option.length <= 100;
    }

    static int indexOf(List<Option> options, byte[] option) {
        for (int i = 0; i < options.size(); i++) {
            if (Arrays.equals(options.get(i).option, option)) {
                return i;
            }
        }
        return -1;
    }

    private static boolean same(List<byte[]> a, List<byte[]> b) {
        if (a.size() != b.size()) {
            return false;
        }
        for (int i = 0; i < a.size(); i++) {
            if (!Arrays.equals(a.get(i), b.get(i))) {
                return false;
            }
        }
        return true;
    }

    private static long idOf(TLRPC.Peer peer) {
        return peer == null ? 0 : peer.user_id != 0 ? peer.user_id : peer.channel_id != 0 ? -peer.channel_id : -peer.chat_id;
    }

    private static TLRPC.Peer peer(long id) {
        if (id > 0) {
            TLRPC.TL_peerUser p = new TLRPC.TL_peerUser();
            p.user_id = id;
            return p;
        }
        TLRPC.TL_peerChannel p = new TLRPC.TL_peerChannel();
        p.channel_id = -id;
        return p;
    }
}
