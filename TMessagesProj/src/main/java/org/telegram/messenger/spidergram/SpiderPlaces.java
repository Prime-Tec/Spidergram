/*
 * Spidergram: end-to-end encryption for chosen Telegram group chats.
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram;

import java.util.ArrayList;

/**
 * Which messages are next to a place in a chat, when some of them are known to this phone only (backup channel,
 * ids below zero). The app looks for neighbours by id, and an id below zero is «older» than any other while its
 * date is usually a recent one: ten such messages were enough to push the wanted one out of its own neighbourhood.
 * Here Telegram's messages are taken by id, as always, and the others stand between them by their date.
 *
 * Only ids and dates are read here, from the indexes of the tables; the caller loads the few chosen messages.
 * No Android in this class, it is tested on a PC.
 */
final class SpiderPlaces {

    /** Asks the database; every row as numbers. */
    interface Rows {
        ArrayList<int[]> get(String sql, int columns) throws Exception;
    }

    /** Within one second all messages of the backup channel are taken together, but not more than so many. */
    private static final int SAME_SECOND = 100;

    private final Rows db;
    private final String from;

    SpiderPlaces(Rows db, long dialogId, long topicId) {
        this.db = db;
        this.from = topicId != 0
                ? " FROM messages_topics WHERE uid = " + dialogId + " AND topic_id = " + topicId
                : " FROM messages_v2 WHERE uid = " + dialogId;
    }

    /** Whether there are messages without an id of Telegram here at all; if not, the app does everything itself. */
    boolean any() throws Exception {
        return !db.get("SELECT mid" + from + " AND mid < 0 LIMIT 1", 1).isEmpty();
    }

    /** The date of a message, -1 if it is not here. */
    int dateOf(int id) throws Exception {
        return first(db.get("SELECT date" + from + " AND mid = " + id + " LIMIT 1", 1), -1);
    }

    /** Telegram's last message at this time, 0 if there is none. */
    int telegramBefore(int date) throws Exception {
        return first(db.get("SELECT mid" + from + " AND mid > 0 AND date <= " + date + " ORDER BY date DESC, mid DESC LIMIT 1", 1), 0);
    }

    /** The id of the last message of the chat, whichever way it came; 0 if there is none. */
    int last() throws Exception {
        ArrayList<int[]> telegram = db.get("SELECT mid, date" + from + " AND mid > 0 ORDER BY mid DESC LIMIT 1", 2);
        int date = telegram.isEmpty() ? 0 : telegram.get(0)[1];
        // the index by date ends with the newest ones: the first below zero is found at once if there is one after Telegram's last
        ArrayList<int[]> local = db.get("SELECT mid" + from + " AND mid < 0 AND date >= " + date + " ORDER BY date DESC, mid ASC LIMIT 1", 1);
        return !local.isEmpty() ? local.get(0)[0] : telegram.isEmpty() ? 0 : telegram.get(0)[0];
    }

    /**
     * Up to half messages up to this one (itself included) and up to half after it.
     *
     * @param target   the message, or 0: the place of Telegram's message x
     * @param x        Telegram's message at that place
     * @param holeMin  Telegram's messages before this id are not known (1: nothing is missing)
     * @param holeMax  the same for messages after this id (0: nothing is missing)
     */
    ArrayList<Integer> around(int target, int x, int holeMin, int holeMax, int half) throws Exception {
        ArrayList<Integer> out = new ArrayList<>();
        ArrayList<int[]> older = x <= 0 ? new ArrayList<>() : db.get("SELECT mid, date" + from + " AND mid > 0 AND mid <= " + x + " AND mid >= " + holeMin + " ORDER BY mid DESC LIMIT " + half, 2);
        int date = target < 0 ? dateOf(target) : older.isEmpty() ? 0 : older.get(0)[1];

        // back in time: nothing before the last of Telegram's messages that can be in it
        int since = !older.isEmpty() && (older.size() == half || holeMin > 1) ? older.get(older.size() - 1)[1] : 0;
        // those of the very second of Telegram's message come after it
        String before = target < 0 ? "(date < " + date + " OR date = " + date + " AND mid >= " + target + ")" : "date < " + date;
        ArrayList<int[]> mine = db.get("SELECT mid, date" + from + " AND mid < 0 AND date >= " + since + " AND date <= " + date + " AND " + before + " ORDER BY date DESC, mid ASC LIMIT " + half, 2);
        int a = 0;
        int b = 0;
        while (out.size() < half && (a < older.size() || b < mine.size())) {
            if (b < mine.size() && (a == older.size() || mine.get(b)[1] >= older.get(a)[1])) {
                out.add(mine.get(b++)[0]);
            } else {
                out.add(older.get(a++)[0]);
            }
        }

        String after = target < 0 ? "(date > " + date + " OR date = " + date + " AND mid < " + target + ")" : "date >= " + date;
        out.addAll(forward(x, after, date, holeMax, half));
        return out;
    }

    /**
     * From where the app goes on when it shows no message of Telegram at all, only ours from one date to another.
     *
     * @return for scrolling down Telegram's last message before them, up the first one after that (as the app has it)
     */
    int edge(boolean down, int date) throws Exception {
        int before = telegramBefore(date);
        if (down) {
            return before;
        }
        return first(db.get("SELECT mid" + from + " AND mid > " + before + " ORDER BY mid ASC LIMIT 1", 1), before == 0 ? Integer.MAX_VALUE : before + 1);
    }

    /**
     * Up to count messages after those that are shown.
     *
     * @param x      Telegram's last message that is shown, or before those that are
     * @param shown  it is shown itself
     * @param date   the date of the last message that is shown
     */
    ArrayList<Integer> after(int x, boolean shown, int date, int holeMax, int count) throws Exception {
        // A page that ended with one of ours has that second complete. If it ended with Telegram's, ours of the same
        // second may follow; should they be shown already, the chat leaves out what it has.
        return forward(x, (shown && dateOf(x) == date ? "date >= " : "date > ") + date, date, holeMax, count);
    }

    private ArrayList<Integer> forward(int x, String after, int date, int holeMax, int count) throws Exception {
        ArrayList<int[]> newer = db.get("SELECT mid, date" + from + " AND mid > " + x + (holeMax > 0 ? " AND mid <= " + holeMax : "") + " ORDER BY mid ASC LIMIT " + count, 2);
        ArrayList<Integer> out = new ArrayList<>();
        int until = Integer.MAX_VALUE;
        if (newer.size() == count || holeMax > 0) {
            // Further messages are known or missing after these: only what stands between them. The last second of a
            // full page may go on with Telegram's, ours come after those, with the next page.
            until = newer.isEmpty() ? 0 : newer.get(newer.size() - 1)[1] - (newer.size() == count ? 1 : 0);
            if (newer.isEmpty() || until < date) {
                for (int[] n : newer) {
                    out.add(n[0]);
                }
                return out;
            }
        }
        ArrayList<int[]> mine = db.get("SELECT mid, date" + from + " AND mid < 0 AND date >= " + date + " AND date <= " + until + " AND " + after + " ORDER BY date ASC, mid DESC LIMIT " + (count + SAME_SECOND), 2);
        int a = 0;
        int b = 0;
        int second = -1;
        while (a < newer.size() || b < mine.size()) {
            boolean my = b < mine.size() && (a == newer.size() || mine.get(b)[1] < newer.get(a)[1]);
            if (out.size() >= count && (!my || mine.get(b)[1] != second)) {
                break; // the next page begins after this second
            }
            int[] n = my ? mine.get(b++) : newer.get(a++);
            out.add(n[0]);
            second = Math.max(second, n[1]);
        }
        return out;
    }

    /** Those of the backup channel from one date to another, the first ones. */
    ArrayList<Integer> between(int since, int until, int max) throws Exception {
        ArrayList<Integer> out = new ArrayList<>();
        for (int[] n : db.get("SELECT mid, date" + from + " AND mid < 0 AND date >= " + since + " AND date <= " + until + " ORDER BY date ASC, mid DESC LIMIT " + max, 2)) {
            out.add(n[0]);
        }
        return out;
    }

    /**
     * Newest first: Telegram's messages by id, the others between them by date. The app compares in pairs, by id or
     * by date, and that has no certain order once there are many of both. Returns positions in the given arrays.
     */
    static int[] order(int[] ids, int[] dates) {
        ArrayList<Integer> telegram = new ArrayList<>();
        ArrayList<Integer> mine = new ArrayList<>();
        for (int i = 0; i < ids.length; i++) {
            (ids[i] < 0 ? mine : telegram).add(i);
        }
        telegram.sort((a, b) -> Integer.compare(ids[b], ids[a]));
        mine.sort((a, b) -> dates[a] != dates[b] ? Integer.compare(dates[b], dates[a]) : Integer.compare(ids[a], ids[b]));
        int[] out = new int[ids.length];
        int a = 0;
        int b = 0;
        for (int i = 0; i < out.length; i++) {
            if (b < mine.size() && (a == telegram.size() || dates[mine.get(b)] >= dates[telegram.get(a)])) {
                out[i] = mine.get(b++);
            } else {
                out[i] = telegram.get(a++);
            }
        }
        return out;
    }

    private static int first(ArrayList<int[]> rows, int otherwise) {
        return rows.isEmpty() ? otherwise : rows.get(0)[0];
    }
}
