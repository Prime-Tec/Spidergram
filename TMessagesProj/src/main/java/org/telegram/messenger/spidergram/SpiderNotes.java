/*
 * Spidergram: end-to-end encryption for chosen Telegram group chats.
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram;

import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;

import org.json.JSONObject;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MediaDataController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.UserObject;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_update;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Notes about messages in ordinary chats: premium reactions, animated emoji in a text, message effects, a wallpaper for
 * both. Telegram takes these only from those who pay, so it does not hear of them at all; everybody with Spidergram who
 * sees the message sees them too.
 *
 * All notes lie in one box on our server that every phone reads, so the server does not learn who reads which chat. A
 * note names its message by a hash of what only those know who have it (chat, author, time, number), and is encrypted
 * with a key made of the same. In a private chat even that is not enough: there it is sealed for the phones of the two.
 * Its author's phone signs it ({@link SpiderCircle}); in a channel, where Telegram does not say who has reacted, a note
 * has no author either.
 */
public final class SpiderNotes {

    static final int REACTION = 1;
    static final int EMOJI = 2;
    static final int EFFECT = 3;
    static final int WALLPAPER = 4;

    /** How a note lies in the box, and one that has been opened with the keys of this phone but not read yet. */
    private static final int COMMON = 1;
    private static final int LETTER = 2;
    private static final int OPENED = 3;

    private static final int VERSION = 1;
    private static final int TAG = 16;
    private static final int SIGNATURE = 64;
    private static final int WRAPPED = SpiderCrypto.KEY_BYTES + SpiderCrypto.TAG_BYTES;
    private static final int MAX_READERS = 16;
    /** As many as Telegram allows with Premium. */
    private static final int MAX_REACTIONS = 3;
    private static final int FLAG_REACTIONS = 1048576;
    private static final int MAX_EMOJI = 230;
    /** A note about emoji: a mark of the text, then where which one is. */
    private static final int EMOJI_HEAD = 4;
    private static final int EMOJI_BYTES = 2 + 1 + 2 + 8;

    private static final int MAX_KEPT = 20_000;
    private static final long KEEP_SECONDS = 100L * 24 * 3600;
    private static final long OUTBOX_SECONDS = 2L * 24 * 3600;

    private SpiderNotes() {
    }

    // ---- which message -------------------------------------------------------------------------------------------

    /** A message, named the same way on every phone that has it. */
    static final class About {
        /** The first half is its name in the common box, the second half makes the key. */
        final byte[] secret;
        /** The two of a private chat, this account and the other one: nobody else has a say there. Elsewhere 0. */
        final long self;
        final long partner;
        /** Who wrote it; 0 = Telegram does not say. */
        final long sender;
        /** A post of a channel: nobody sees who reacts to it. */
        final boolean anonymous;
        /** Tells apart messages of one person in one second; 0 = not needed. Odd for a text, which may be edited. */
        final long content;
        final boolean edited;

        About(byte[] secret, long self, long partner, long sender, boolean anonymous, long content, boolean edited) {
            this.secret = secret;
            this.self = self;
            this.partner = partner;
            this.sender = sender;
            this.anonymous = anonymous;
            this.content = content;
            this.edited = edited;
        }

        long name() {
            return ByteBuffer.wrap(secret).getLong();
        }

        long name2() {
            return ByteBuffer.wrap(secret).getLong(8);
        }

        byte[] tag() {
            return Arrays.copyOf(secret, TAG);
        }

        byte[] key() {
            return SpiderCrypto.hkdf(Arrays.copyOfRange(secret, TAG, 32), null, ascii("spidergram/note/1/key"), SpiderCrypto.KEY_BYTES);
        }

        boolean fits(long other) {
            return content == 0 || other == content || edited && (other & 1) == 1 && (content & 1) == 1;
        }
    }

    private static byte[] ascii(String s) {
        return s.getBytes(StandardCharsets.US_ASCII);
    }

    /** Null if there cannot be notes about this message. */
    static About of(int account, TLRPC.Message m) {
        long me = SpiderKeys.uidOf(account);
        if (m == null || me == 0 || m.id <= 0 || m.date <= 0 || m.peer_id == null) {
            return null;
        }
        long dialogId = MessageObject.getDialogId(m);
        if (dialogId == 0 || dialogId == me || DialogObject.isEncryptedDialog(dialogId) || SpiderMarks.isEncrypted(account, dialogId, m.id)) {
            return null;
        }
        ByteBuffer b = ByteBuffer.allocate(48);
        long partner = 0;
        long sender = 0;
        long content = 0;
        boolean anonymous = false;
        if (isCopyOfPost(m)) {
            b.put((byte) 'c').putLong(m.fwd_from.saved_from_peer.channel_id).putLong(m.fwd_from.saved_from_msg_id).putLong(m.fwd_from.date).putLong(0);
            anonymous = true;
        } else if (m.peer_id.channel_id != 0) {
            sender = m.post || m.from_id == null ? 0 : m.from_id.user_id;
            anonymous = m.post;
            b.put((byte) 'c').putLong(m.peer_id.channel_id).putLong(m.id).putLong(m.date).putLong(sender);
        } else if (m.peer_id.chat_id != 0) {
            sender = m.from_id == null ? 0 : m.from_id.user_id;
            content = contentOf(m);
            b.put((byte) 'g').putLong(m.peer_id.chat_id).putLong(0).putLong(m.date).putLong(sender);
        } else {
            partner = dialogId;
            sender = m.out ? me : dialogId;
            content = contentOf(m);
            b.put((byte) 'u').putLong(Math.min(me, partner)).putLong(Math.max(me, partner)).putLong(m.date).putLong(sender);
        }
        byte[] secret = SpiderControl.sha256(ascii("spidergram/note/1"), Arrays.copyOf(b.array(), b.position()));
        return new About(secret, partner == 0 ? 0 : me, partner, sender, anonymous, content, m.edit_date != 0);
    }

    /** Different for two messages of one second, the same on every phone. */
    private static long contentOf(TLRPC.Message m) {
        TLRPC.MessageMedia media = m.media;
        String what;
        boolean text = false;
        if (media != null && media.photo != null && !(media instanceof TLRPC.TL_messageMediaWebPage)) {
            what = "p" + media.photo.id;
        } else if (media != null && media.document != null && !(media instanceof TLRPC.TL_messageMediaWebPage)) {
            what = "d" + media.document.id;
        } else if (media == null || media instanceof TLRPC.TL_messageMediaEmpty || media instanceof TLRPC.TL_messageMediaWebPage) {
            what = "t" + squeezed(m.message);
            text = true;
        } else {
            what = "m";
        }
        long hash = ByteBuffer.wrap(SpiderControl.sha256(what.getBytes(StandardCharsets.UTF_8))).getLong();
        return text ? hash | 1 : hash & ~1L | 2;
    }

    /** Without its spaces: the server may trim a text. */
    private static String squeezed(String text) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; text != null && i < text.length(); i++) {
            char c = text.charAt(i);
            if (c > ' ' && !Character.isSpaceChar(c)) {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    // ---- how a note is written -----------------------------------------------------------------------------------

    /** One thing one person says about one message; the newest of a kind counts. */
    static final class Note {
        /** Who says it. Negative: somebody in a channel, whom nobody is to know. */
        long author;
        long device;
        int date;
        long content;
        int kind;
        byte[] data;
        /** What the signature is about, and the signature. */
        byte[] signed;
        byte[] signature;
    }

    /** version, author, device, date, content, kind, length, data, zeros up to a multiple of 32, signature */
    static byte[] pack(Note n, byte[] tag, SpiderCircle.Me me) {
        int size = 1 + 8 + 8 + 4 + 8 + 1 + 2 + n.data.length;
        ByteBuffer b = ByteBuffer.allocate((size + 31) / 32 * 32);
        b.put((byte) VERSION).putLong(n.author).putLong(n.device).putInt(n.date).putLong(n.content).put((byte) n.kind).putShort((short) n.data.length).put(n.data);
        byte[] body = b.array();
        return SpiderControl.concat(body, n.author < 0 ? new byte[SIGNATURE] : me.sign("spidergram/about/1", tag, body));
    }

    /** Null if it cannot be read. Whether it is genuine is another question: {@link #isGenuine}. */
    static Note unpack(byte[] raw) {
        try {
            Note n = new Note();
            ByteBuffer b = ByteBuffer.wrap(raw, 0, raw.length - SIGNATURE);
            if (b.get() != VERSION) {
                return null;
            }
            n.author = b.getLong();
            n.device = b.getLong();
            n.date = b.getInt();
            n.content = b.getLong();
            n.kind = b.get();
            n.data = new byte[b.getShort() & 0xffff];
            b.get(n.data);
            n.signed = Arrays.copyOf(raw, raw.length - SIGNATURE);
            n.signature = Arrays.copyOfRange(raw, raw.length - SIGNATURE, raw.length);
            return n;
        } catch (RuntimeException e) {
            return null;
        }
    }

    static boolean isGenuine(Note n, byte[] tag, SpiderCircle.Device device) {
        return SpiderPq.ed25519Verify(device.signing, SpiderControl.concat(ascii("spidergram/about/1"), tag, n.signed), n.signature);
    }

    /** For everybody who has the message. */
    static byte[] sealCommon(About about, byte[] note) {
        byte[] nonce = SpiderCrypto.randomBytes(SpiderCrypto.NONCE_BYTES);
        byte[] tag = about.tag();
        return SpiderControl.concat(new byte[]{COMMON}, tag, nonce, SpiderCrypto.aeadSeal(about.key(), nonce, note, tag));
    }

    /** Null if it is about another message after all. */
    static byte[] openCommon(About about, byte[] d) {
        int at = 1 + TAG + SpiderCrypto.NONCE_BYTES;
        try {
            return SpiderCrypto.aeadOpen(about.key(), Arrays.copyOfRange(d, 1 + TAG, at), Arrays.copyOfRange(d, at, d.length), about.tag());
        } catch (Exception e) {
            return null;
        }
    }

    private static byte[] wrapKey(byte[] shared, byte[] sender, byte[] reader) {
        return SpiderCrypto.hkdf(shared, SpiderControl.concat(sender, reader), ascii("spidergram/note/1/letter"), SpiderCrypto.KEY_BYTES);
    }

    /** For these phones only. How many they are is rounded up, and who they are cannot be seen. */
    static byte[] sealLetter(List<byte[]> readers, byte[] tag, byte[] note) throws SpiderCrypto.AuthenticationException {
        SpiderPq.KeyPair once = SpiderPq.x25519Generate();
        byte[] key = SpiderCrypto.randomBytes(SpiderCrypto.KEY_BYTES);
        int n = Math.min(MAX_READERS, readers.size());
        int places = Math.min(MAX_READERS, (n + 3) / 4 * 4);
        ByteBuffer b = ByteBuffer.allocate(1 + 32 + 1 + places * WRAPPED);
        b.put((byte) LETTER).put(once.publicKey).put((byte) places);
        for (int i = 0; i < places; i++) {
            b.put(i < n ? SpiderCrypto.aeadSeal(wrapKey(SpiderPq.x25519(once.privateKey, readers.get(i)), once.publicKey, readers.get(i)),
                    new byte[SpiderCrypto.NONCE_BYTES], key, null) : SpiderCrypto.randomBytes(WRAPPED));
        }
        byte[] nonce = SpiderCrypto.randomBytes(SpiderCrypto.NONCE_BYTES);
        return SpiderControl.concat(b.array(), nonce, SpiderCrypto.aeadSeal(key, nonce, SpiderControl.concat(tag, note), once.publicKey));
    }

    /** The name of the message and the note about it, or null if it is not for this phone. */
    static byte[] openLetter(SpiderCircle.Me me, byte[] d) {
        try {
            ByteBuffer b = ByteBuffer.wrap(d);
            b.get();
            byte[] sender = new byte[32];
            b.get(sender);
            int places = b.get();
            if (places <= 0 || places > MAX_READERS) {
                return null;
            }
            byte[] wrapKey = wrapKey(SpiderPq.x25519(me.opening, sender), sender, me.openingPublic);
            byte[] key = null;
            for (int i = 0; i < places; i++) {
                byte[] wrapped = new byte[WRAPPED];
                b.get(wrapped);
                if (key == null) {
                    try {
                        key = SpiderCrypto.aeadOpen(wrapKey, new byte[SpiderCrypto.NONCE_BYTES], wrapped, null);
                    } catch (SpiderCrypto.AuthenticationException e) {
                        // for another phone
                    }
                }
            }
            if (key == null) {
                return null;
            }
            byte[] nonce = new byte[SpiderCrypto.NONCE_BYTES];
            b.get(nonce);
            byte[] rest = new byte[b.remaining()];
            b.get(rest);
            byte[] open = SpiderCrypto.aeadOpen(key, nonce, rest, sender);
            return open.length > TAG + SIGNATURE ? open : null;
        } catch (Exception e) {
            return null;
        }
    }

    // ---- kept on this phone --------------------------------------------------------------------------------------

    /** A note that has been read and is genuine. */
    static final class Row {
        final long name2;
        final long author;
        final int kind;
        final int date;
        final long content;
        /** The account of this phone it comes from, else 0. */
        final long own;
        final byte[] data;

        Row(long name2, long author, int kind, int date, long content, long own, byte[] data) {
            this.name2 = name2;
            this.author = author;
            this.kind = kind;
            this.date = date;
            this.content = content;
            this.own = own;
            this.data = data;
        }
    }

    /** The names of all messages there is a note about, so that for the others nothing has to be read. Null = not loaded. */
    private static Names names;
    private static final LinkedHashMap<Long, ArrayList<Row>> loaded = new LinkedHashMap<Long, ArrayList<Row>>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Long, ArrayList<Row>> eldest) {
            return SpiderCircle.database() != null && size() > 300;
        }
    };
    /** Author -> the messages with a note that waits for the author's card. */
    private static final HashMap<Long, HashSet<Long>> waiting = new HashMap<>();
    private static int added;

    /** Caller holds the lock, as everywhere below where the database is used. */
    static void create(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE IF NOT EXISTS notes(name INTEGER, name2 INTEGER, author INTEGER, kind INTEGER, date INTEGER, content INTEGER, own INTEGER, owner INTEGER, data BLOB, PRIMARY KEY(name, name2, author, kind, content))");
        // Those that wait for their message, or for the card of their author.
        db.execSQL("CREATE TABLE IF NOT EXISTS closed(name INTEGER, name2 INTEGER, owner INTEGER, came INTEGER, d BLOB)");
        db.execSQL("CREATE INDEX IF NOT EXISTS closed_name ON closed(name)");
        db.execSQL("CREATE TABLE IF NOT EXISTS outbox(id INTEGER PRIMARY KEY AUTOINCREMENT, owner INTEGER, partner INTEGER, secret BLOB, author INTEGER, date INTEGER, content INTEGER, kind INTEGER, data BLOB, came INTEGER)");
    }

    /** A set of numbers in little memory. */
    static final class Names {
        private long[] slots = new long[256];
        private int size;

        private static int place(long n, int length) {
            return (int) (n ^ n >>> 32) & length - 1;
        }

        void add(long n) {
            if (n == 0 || has(n)) {
                return;
            }
            if (size * 2 >= slots.length) {
                long[] old = slots;
                slots = new long[old.length * 2];
                for (long o : old) {
                    if (o != 0) {
                        put(o);
                    }
                }
            }
            put(n);
            size++;
        }

        private void put(long n) {
            int i = place(n, slots.length);
            while (slots[i] != 0) {
                i = i + 1 & slots.length - 1;
            }
            slots[i] = n;
        }

        boolean has(long n) {
            for (int i = place(n, slots.length); slots[i] != 0; i = i + 1 & slots.length - 1) {
                if (slots[i] == n) {
                    return true;
                }
            }
            return false;
        }

        int size() {
            return size;
        }
    }

    private static Names names() {
        if (names != null) {
            return names;
        }
        SQLiteDatabase db = SpiderCircle.database();
        names = new Names();
        if (db != null) {
            try {
                trim(db);
                try (Cursor c = db.rawQuery("SELECT name FROM notes UNION SELECT name FROM closed", null)) {
                    while (c.moveToNext()) {
                        names.add(c.getLong(0));
                    }
                }
            } catch (Throwable e) {
                FileLog.e(e);
            }
        }
        return names;
    }

    /** Drops what is too old, and the oldest beyond the limit. */
    private static void trim(SQLiteDatabase db) {
        added = 0;
        long oldest = SpiderCircle.clock() - KEEP_SECONDS;
        db.execSQL("DELETE FROM notes WHERE date < " + oldest);
        db.execSQL("DELETE FROM closed WHERE came < " + oldest);
        db.execSQL("DELETE FROM notes WHERE rowid IN (SELECT rowid FROM notes ORDER BY date DESC LIMIT -1 OFFSET " + MAX_KEPT + ")");
        db.execSQL("DELETE FROM closed WHERE rowid IN (SELECT rowid FROM closed ORDER BY rowid DESC LIMIT -1 OFFSET " + MAX_KEPT + ")");
    }

    private static void noteAdded(int n) {
        added += n;
        SQLiteDatabase db = SpiderCircle.database();
        if (added > 1000 && db != null) {
            trim(db);
        }
    }

    /** All that is known about messages with this name. */
    private static ArrayList<Row> rows(long name) {
        ArrayList<Row> rows = loaded.get(name);
        if (rows != null) {
            return rows;
        }
        rows = new ArrayList<>();
        SQLiteDatabase db = SpiderCircle.database();
        if (db != null) {
            try (Cursor c = db.rawQuery("SELECT name2, author, kind, date, content, own, data FROM notes WHERE name = " + name, null)) {
                while (c.moveToNext()) {
                    rows.add(new Row(c.getLong(0), c.getLong(1), c.getInt(2), c.getInt(3), c.getLong(4), c.getLong(5), c.getBlob(6)));
                }
            }
        }
        loaded.put(name, rows);
        return rows;
    }

    /** True if it says something new. */
    private static boolean keep(About about, Row n, long owner) {
        ArrayList<Row> rows = rows(about.name());
        for (int i = 0; i < rows.size(); i++) {
            Row r = rows.get(i);
            if (r.name2 == n.name2 && r.author == n.author && r.kind == n.kind && r.content == n.content) {
                if (r.date >= n.date) {
                    return false;
                }
                rows.remove(i);
                break;
            }
        }
        rows.add(n);
        names().add(about.name());
        SQLiteDatabase db = SpiderCircle.database();
        if (db != null) {
            db.execSQL("INSERT OR REPLACE INTO notes(name, name2, author, kind, date, content, own, owner, data) VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    new Object[]{about.name(), n.name2, n.author, n.kind, n.date, n.content, n.own, owner, n.data});
            noteAdded(1);
        }
        return true;
    }

    /** Everything genuine that is said about this message. Notes that waited for it are read now. */
    private static ArrayList<Row> about(About about) {
        ArrayList<Row> out = new ArrayList<>();
        synchronized (SpiderCircle.lock) {
            if (!names().has(about.name())) {
                return out;
            }
            read(about);
            for (Row r : rows(about.name())) {
                if (r.name2 != about.name2() || !about.fits(r.content) || !allowed(about, r.author, r.kind)) {
                    continue;
                }
                // One of a kind from everybody: the one about exactly this text, else the newest about what it was before.
                boolean better = true;
                for (int i = out.size() - 1; i >= 0 && better; i--) {
                    Row o = out.get(i);
                    if (o.author == r.author && o.kind == r.kind) {
                        better = o.content == about.content ? r.content == about.content && r.date > o.date : r.content == about.content || r.date > o.date;
                        if (better) {
                            out.remove(i);
                        }
                    }
                }
                if (better) {
                    out.add(r);
                }
            }
        }
        Collections.sort(out, (a, b) -> a.date != b.date ? Integer.compare(a.date, b.date) : Long.compare(a.author, b.author));
        return out;
    }

    /** What is written in a message only its author can say. */
    private static boolean allowed(About about, long author, int kind) {
        if (author < 0) {
            return about.anonymous && kind == REACTION;
        }
        if (about.anonymous || author == 0) {
            return false;
        }
        boolean isPrivate = about.partner != 0;
        if (isPrivate && author != about.partner && author != about.self) {
            return false;
        }
        return kind == REACTION || kind == WALLPAPER && isPrivate || kind == EMOJI && author == about.sender || kind == EFFECT && author == about.sender && isPrivate;
    }

    private static void read(About about) {
        SQLiteDatabase db = SpiderCircle.database();
        if (db == null) {
            return;
        }
        ArrayList<Long> done = new ArrayList<>();
        try (Cursor c = db.rawQuery("SELECT rowid, owner, d FROM closed WHERE name = " + about.name() + " AND name2 = " + about.name2(), null)) {
            while (c.moveToNext()) {
                byte[] d = c.getBlob(2);
                byte[] raw = d[0] == OPENED ? Arrays.copyOfRange(d, 1, d.length) : openCommon(about, d);
                Note n = raw == null ? null : unpack(raw);
                boolean read = true;
                if (n != null && n.data.length > 0 && allowed(about, n.author, n.kind)) {
                    SpiderCircle.Card card = n.author < 0 ? null : SpiderCircle.cardOf(n.author);
                    SpiderCircle.Device device = card == null ? null : card.device(n.device);
                    if (n.author > 0 && device == null) {
                        // Not known yet, or this phone knows an old card. It is tried again when a new one comes.
                        HashSet<Long> l = waiting.get(n.author);
                        if (l == null) {
                            waiting.put(n.author, l = new HashSet<>());
                            SpiderCircle.want(n.author);
                        }
                        l.add(about.name());
                        read = false;
                    } else if (n.author < 0 || isGenuine(n, about.tag(), device)) {
                        keep(about, new Row(about.name2(), n.author, n.kind, n.date, n.content, 0, n.data), c.getLong(1));
                    }
                }
                if (read) {
                    done.add(c.getLong(0));
                }
            }
        }
        for (long id : done) {
            db.execSQL("DELETE FROM closed WHERE rowid = " + id);
        }
    }

    static void forgetAccount(long uid) {
        synchronized (SpiderCircle.lock) {
            SQLiteDatabase db = SpiderCircle.database();
            loaded.clear();
            places.clear();
            if (db != null) {
                try {
                    db.execSQL("DELETE FROM notes WHERE owner = " + uid);
                    db.execSQL("DELETE FROM closed WHERE owner = " + uid);
                    db.execSQL("DELETE FROM outbox WHERE owner = " + uid);
                } catch (Throwable e) {
                    FileLog.e(e);
                }
            }
        }
    }

    // ---- from the server -----------------------------------------------------------------------------------------

    /** SpiderCircle: what is new in the box. */
    static void onArrived(List<byte[]> items) {
        if (items.isEmpty()) {
            return;
        }
        HashSet<Long> about = new HashSet<>();
        Collection<SpiderCircle.Me> mine = SpiderCircle.joined();
        ArrayList<Object[]> rows = new ArrayList<>();
        long now = SpiderCircle.clock();
        for (byte[] d : items) {
            if (d.length > 1 + TAG + SpiderCrypto.NONCE_BYTES + SpiderCrypto.TAG_BYTES + SIGNATURE && d[0] == COMMON) {
                ByteBuffer b = ByteBuffer.wrap(d, 1, TAG);
                rows.add(new Object[]{b.getLong(), b.getLong(), 0L, now, d});
            } else if (d.length > 0 && d[0] == LETTER) {
                for (SpiderCircle.Me me : mine) {
                    byte[] open = openLetter(me, d);
                    if (open != null) {
                        ByteBuffer b = ByteBuffer.wrap(open);
                        rows.add(new Object[]{b.getLong(), b.getLong(), me.uid, now, SpiderControl.concat(new byte[]{OPENED}, Arrays.copyOfRange(open, TAG, open.length))});
                        break;
                    }
                }
            }
        }
        if (rows.isEmpty()) {
            return;
        }
        synchronized (SpiderCircle.lock) {
            SQLiteDatabase db = SpiderCircle.database();
            if (db == null) {
                return;
            }
            names();
            db.beginTransaction();
            try {
                for (Object[] r : rows) {
                    db.execSQL("INSERT INTO closed(name, name2, owner, came, d) VALUES(?, ?, ?, ?, ?)", r);
                }
                db.setTransactionSuccessful();
            } finally {
                db.endTransaction();
            }
            for (Object[] r : rows) {
                names.add((Long) r[0]);
                about.add((Long) r[0]);
            }
            noteAdded(rows.size());
        }
        SpiderNotesUi.refresh(about);
    }

    /** SpiderCircle: these people's cards have come, or changed. */
    static void onCards(Collection<Long> people) {
        HashSet<Long> about = new HashSet<>();
        synchronized (SpiderCircle.lock) {
            for (long uid : people) {
                HashSet<Long> l = waiting.remove(uid);
                if (l != null) {
                    about.addAll(l);
                }
            }
        }
        SpiderNotesUi.refresh(about);
    }

    // ---- to the server -------------------------------------------------------------------------------------------

    /** Who this account is when it reacts to a post: always the same for one post, and nobody can tell whose it is. */
    private static long unnamed(SpiderCircle.Me me, About about) {
        return ByteBuffer.wrap(SpiderControl.sha256(ascii("spidergram/unnamed/1"), me.signing, about.secret)).getLong() | Long.MIN_VALUE;
    }

    /** Keeps something this account says about a message, and tells the others. False if it says nothing new. */
    static boolean say(long me, About about, int kind, byte[] data) {
        SpiderCircle.Me keys = SpiderCircle.keysOf(me, false);
        if (keys == null || !SpiderCircle.on(me)) {
            return false;
        }
        long author = about.anonymous ? unnamed(keys, about) : me;
        if (!allowed(about, author, kind)) {
            return false;
        }
        synchronized (SpiderCircle.lock) {
            Row before = null;
            for (Row r : about(about)) {
                if (r.author == author && r.kind == kind) {
                    before = r;
                }
            }
            if (before == null ? isNothing(kind, data) : Arrays.equals(before.data, data)) {
                return false;
            }
            int date = Math.max((int) SpiderCircle.clock(), before == null ? 0 : before.date + 1);
            keep(about, new Row(about.name2(), author, kind, date, about.content, me, data), about.partner == 0 ? 0 : me);
            SQLiteDatabase db = SpiderCircle.database();
            if (db != null) {
                db.execSQL("DELETE FROM outbox WHERE owner = ? AND kind = ? AND secret = ?", new Object[]{me, kind, about.secret});
                db.execSQL("INSERT INTO outbox(owner, partner, secret, author, date, content, kind, data, came) VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?)",
                        new Object[]{me, about.partner, about.secret, author, date, about.content, kind, data, SpiderCircle.clock()});
            }
        }
        SpiderCircle.wake(100);
        return true;
    }

    /** Whether there is something of this kind already that this account says about the message. */
    static boolean hasSaid(long me, About about, int kind) {
        for (Row r : about(about)) {
            if (r.author == me && r.kind == kind) {
                return true;
            }
        }
        return false;
    }

    private static boolean isNothing(int kind, byte[] data) {
        return kind == REACTION && (data.length == 0 || data[0] == 0) || kind == EMOJI && data.length <= EMOJI_HEAD;
    }

    /** SpiderCircle: sends what waits. */
    static void post() throws Exception {
        for (int i = 0; i < 30; i++) {
            long id = 0;
            long owner = 0;
            About about = null;
            Note n = new Note();
            synchronized (SpiderCircle.lock) {
                SQLiteDatabase db = SpiderCircle.database();
                if (db == null) {
                    return;
                }
                db.execSQL("DELETE FROM outbox WHERE came < " + (SpiderCircle.clock() - OUTBOX_SECONDS));
                try (Cursor c = db.rawQuery("SELECT id, owner, partner, secret, author, date, content, kind, data FROM outbox ORDER BY id", null)) {
                    while (c.moveToNext() && about == null) {
                        if (!SpiderCircle.on(c.getLong(1))) {
                            continue; // it waits until this account takes part again
                        }
                        id = c.getLong(0);
                        owner = c.getLong(1);
                        n.author = c.getLong(4);
                        n.date = c.getInt(5);
                        n.content = c.getLong(6);
                        n.kind = c.getInt(7);
                        n.data = c.getBlob(8);
                        about = new About(c.getBlob(3), owner, c.getLong(2), 0, false, 0, false);
                    }
                }
            }
            SpiderCircle.Me me = about == null ? null : SpiderCircle.keysOf(owner, false);
            if (me == null) {
                return;
            }
            n.device = n.author < 0 ? 0 : me.device;
            byte[] note = pack(n, about.tag(), me);
            byte[] d = null;
            if (about.partner == 0) {
                d = sealCommon(about, note);
            } else {
                ArrayList<byte[]> readers = readers(me, about.partner);
                if (!readers.isEmpty()) {
                    d = sealLetter(readers, about.tag(), note);
                }
            }
            int[] status = {200};
            if (d != null) {
                byte[] person = SpiderCircle.personOf(owner);
                JSONObject r = new JSONObject();
                r.put("op", "note");
                r.put("h", SpiderControl.toHex(person));
                r.put("dev", SpiderCircle.deviceName(me));
                r.put("d", SpiderCircle.b64(d));
                r.put("sig", SpiderCircle.b64(me.sign("spidergram/note/1", person, SpiderControl.longBytes(me.device), d)));
                SpiderCircle.ask(r, status);
            }
            if (status[0] == 404) {
                SpiderCircle.onForgotten(owner);
                continue;
            }
            if (status[0] != 200 && status[0] != 400 && status[0] != 413) {
                throw new java.io.IOException("HTTP " + status[0]); // later
            }
            synchronized (SpiderCircle.lock) {
                SQLiteDatabase db = SpiderCircle.database();
                if (db != null) {
                    db.execSQL("DELETE FROM outbox WHERE id = " + id);
                }
            }
        }
        SpiderCircle.wake(1000); // there may be more
    }

    /** The phones of the other person, and the other phones of this one. */
    private static ArrayList<byte[]> readers(SpiderCircle.Me me, long partner) {
        ArrayList<byte[]> out = new ArrayList<>();
        for (long uid : new long[]{partner, me.uid}) {
            SpiderCircle.Card card = SpiderCircle.cardOf(uid);
            for (int i = 0; card != null && i < card.devices.size(); i++) {
                if (card.devices.get(i).id != me.device) {
                    out.add(card.devices.get(i).opening);
                }
            }
        }
        return out;
    }

    // ---- shown in the message ------------------------------------------------------------------------------------

    /** In TL_reactionCount.flags: how many of them Telegram does not know of, and whether the choice of this account is one of them. */
    private static final int OURS_SHIFT = 16;
    private static final int OURS_MASK = 0xfff << OURS_SHIFT;
    private static final int CHOSEN_BY_US = 1 << 28;
    /** In TL_messagePeerReaction.flags. */
    private static final int OURS = 1 << 30;

    /** What Telegram says about the reactions to a message that has notes, or is about to get one of this account. */
    private static final class Place {
        final About about;
        TLRPC.TL_messageReactions telegram;

        Place(About about, TLRPC.TL_messageReactions telegram) {
            this.about = about;
            this.telegram = telegram;
        }
    }

    private static final LinkedHashMap<String, Place> places = new LinkedHashMap<String, Place>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Place> eldest) {
            return size() > 500;
        }
    };

    private static String placeOf(int account, long dialogId, int msgId) {
        return account + ":" + dialogId + ":" + msgId;
    }

    static boolean isOurs(TLRPC.MessagePeerReaction p) {
        return p != null && (p.flags & OURS) != 0;
    }

    /** MessageObject.updateReactions: this account has chosen it, but Telegram does not know. */
    public static boolean isChosenByUs(TLRPC.ReactionCount c) {
        return c != null && (c.flags & CHOSEN_BY_US) != 0;
    }

    private static boolean hasOurs(TLRPC.TL_messageReactions r) {
        if (r == null) {
            return false;
        }
        for (TLRPC.ReactionCount c : r.results) {
            if (c != null && (c.flags & (OURS_MASK | CHOSEN_BY_US)) != 0) {
                return true;
            }
        }
        return false;
    }

    /** A copy with nothing in it but what Telegram said. */
    static TLRPC.TL_messageReactions withoutOurs(TLRPC.TL_messageReactions from) {
        TLRPC.TL_messageReactions r = SpiderChanges.copy(from);
        for (int i = r.results.size() - 1; i >= 0; i--) {
            TLRPC.ReactionCount c = r.results.get(i);
            c.count -= (c.flags & OURS_MASK) >>> OURS_SHIFT;
            if ((c.flags & CHOSEN_BY_US) != 0) {
                c.chosen = false;
                c.chosen_order = 0;
                c.flags &= ~1;
            }
            c.flags &= ~(OURS_MASK | CHOSEN_BY_US);
            if (c.count <= 0) {
                r.results.remove(i);
            }
        }
        for (int i = r.recent_reactions.size() - 1; i >= 0; i--) {
            if (isOurs(r.recent_reactions.get(i))) {
                r.recent_reactions.remove(i);
            }
        }
        return r;
    }

    /** Adds the reactions out of the notes to those Telegram knows. */
    static void addOurs(TLRPC.TL_messageReactions r, List<Row> rows, long me) {
        int order = 0;
        for (TLRPC.ReactionCount c : r.results) {
            order = Math.max(order, c.chosen_order);
        }
        for (Row row : rows) {
            ArrayList<SpiderRelayCodec.Reaction> list = row.kind == REACTION ? SpiderRelayCodec.reactions(row.data) : null;
            boolean mine = row.own == me || row.author == me;
            for (int i = 0; list != null && i < list.size() && i < MAX_REACTIONS; i++) {
                TLRPC.Reaction reaction = SpiderChanges.toTelegram(list.get(i));
                TLRPC.ReactionCount c = SpiderChanges.countOf(r, reaction);
                boolean there = mine && c != null && c.chosen; // since then Telegram has been told
                for (TLRPC.MessagePeerReaction p : r.recent_reactions) {
                    there |= p.peer_id != null && p.peer_id.user_id == row.author && SpiderChanges.same(p.reaction, reaction);
                }
                if (there) {
                    continue;
                }
                if (c == null) {
                    c = new TLRPC.TL_reactionCount();
                    c.reaction = reaction;
                    r.results.add(c);
                }
                c.count++;
                c.flags += 1 << OURS_SHIFT;
                if (mine) {
                    c.chosen = true;
                    c.chosen_order = ++order;
                    c.flags |= 1 | CHOSEN_BY_US;
                }
                if (r.can_see_list && row.author > 0) {
                    TLRPC.TL_messagePeerReaction p = new TLRPC.TL_messagePeerReaction();
                    p.peer_id = new TLRPC.TL_peerUser();
                    p.peer_id.user_id = row.author;
                    p.reaction = reaction;
                    p.date = row.date;
                    p.flags = OURS;
                    r.recent_reactions.add(p);
                    r.flags |= 2;
                }
            }
        }
    }

    /**
     * MessageObject: this message is about to be shown. Everything the notes say is put into it. True if that changes
     * more than its reactions; those are then always another object.
     */
    public static boolean onShow(int account, TLRPC.Message m) {
        if (m == null) {
            return false;
        }
        boolean changed = false;
        try {
            boolean ours = hasOurs(m.reactions);
            boolean on = SpiderCircle.on(account);
            boolean wall = on && SpiderWalls.isWall(m);
            if (on) {
                expect(m);
            }
            if (!ours && !wall && (!on || !hasNames())) {
                return false;
            }
            About about = on ? of(account, m) : null;
            List<Row> rows = about == null ? Collections.<Row>emptyList() : about(about);
            boolean reacted = false;
            boolean forBoth = false;
            boolean takenOff = false;
            for (Row r : rows) {
                if (r.kind == REACTION) {
                    reacted = true;
                } else if (r.kind == WALLPAPER) {
                    forBoth |= r.author == about.sender && r.data[0] == SpiderWalls.FOR_BOTH;
                    takenOff |= r.author != about.sender && r.data[0] == SpiderWalls.TAKEN_OFF;
                } else if (r.kind == EMOJI) {
                    changed |= putEmoji(m, r.data, r.date);
                } else if (r.kind == EFFECT && m.effect == 0 && r.data.length == 8) {
                    m.effect = ByteBuffer.wrap(r.data).getLong();
                    m.flags2 |= 4;
                    changed = true;
                }
            }
            if (wall && about != null && about.partner != 0) {
                changed |= SpiderWalls.onShow(account, m, about.partner, forBoth, takenOff);
            }
            if (!ours && !reacted) {
                return changed;
            }
            TLRPC.TL_messageReactions telegram = withoutOurs(m.reactions);
            if (m.reactions == null) {
                telegram.can_see_list = canSeeList(m);
            }
            if (about != null) {
                synchronized (SpiderCircle.lock) {
                    places.put(placeOf(account, dialogOf(m), idOf(m)), new Place(about, telegram));
                }
            }
            TLRPC.TL_messageReactions now = SpiderChanges.copy(telegram);
            addOurs(now, rows, SpiderKeys.uidOf(account));
            m.reactions = now;
            m.flags |= FLAG_REACTIONS;
        } catch (Throwable e) {
            FileLog.e(e); // the message is shown as Telegram has it
        }
        return changed;
    }

    /** A message has just come from somebody with Spidergram: a note about it may be on its way. */
    private static void expect(TLRPC.Message m) {
        boolean wall = SpiderWalls.isWall(m);
        if (m.out || m.date < SpiderCircle.clock() - 15 || !wall && (m.message == null || m.message.isEmpty()) || m.peer_id == null) {
            return;
        }
        long from = m.peer_id.user_id != 0 ? MessageObject.getDialogId(m) : m.from_id == null ? 0 : m.from_id.user_id;
        if (SpiderCircle.knows(from) && (m.peer_id.user_id != 0 || hasEmoji(m.message))) {
            SpiderCircle.expect();
        }
    }

    /** Roughly: whether there may be an emoji in it. */
    private static boolean hasEmoji(String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (Character.isSurrogate(c) || c >= 0x2100 && c < 0x2c00 || c == 0x20e3) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasNames() {
        synchronized (SpiderCircle.lock) {
            return names().size() > 0;
        }
    }

    /** Whether Telegram lets everybody see who has reacted. It does in private chats and groups. */
    private static boolean canSeeList(TLRPC.Message m) {
        return !m.post;
    }

    /** MessagesController: Telegram says anew what reactions a message has (the update is changed in place). */
    public static void mergeReactions(int account, long dialogId, int msgId, TLRPC.TL_messageReactions reactions) {
        if (reactions == null) {
            return;
        }
        try {
            Place place;
            synchronized (SpiderCircle.lock) {
                place = places.get(placeOf(account, dialogId, msgId));
            }
            if (place == null || !SpiderCircle.on(account)) {
                return;
            }
            TLRPC.TL_messageReactions telegram = SpiderChanges.copy(reactions);
            if (reactions.min) { // it does not say what this account has chosen
                for (TLRPC.ReactionCount c : place.telegram.results) {
                    TLRPC.ReactionCount now = c.chosen ? SpiderChanges.countOf(telegram, c.reaction) : null;
                    if (now != null) {
                        now.chosen = true;
                        now.chosen_order = c.chosen_order;
                        now.flags |= 1;
                    }
                }
            }
            place.telegram = telegram;
            addOurs(reactions, about(place.about), SpiderKeys.uidOf(account));
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    // ---- reactions of this account -------------------------------------------------------------------------------

    /**
     * True if this account may put reactions on the message that Telegram sells: those with Spidergram will see them. In
     * encrypted chats the mailbox takes them there, elsewhere a note.
     */
    public static boolean isOpen(MessageObject object) {
        if (object == null || object.messageOwner == null || UserConfig.getInstance(object.currentAccount).isPremium()) {
            return false;
        }
        try {
            int account = object.currentAccount;
            long me = SpiderKeys.uidOf(account);
            long dialogId = dialogOf(object.messageOwner);
            if (me == 0 || dialogId == 0 || dialogId == me || DialogObject.isEncryptedDialog(dialogId) || isDisguised(account, dialogId)) {
                return false;
            }
            if (SpiderRelay.wireOf(me, dialogId, idOf(object.messageOwner)) != null) {
                return SpiderAuto.self(me, dialogId) != null;
            }
            return SpiderCircle.on(me) && of(account, object.messageOwner) != null;
        } catch (Throwable e) {
            FileLog.e(e);
            return false;
        }
    }

    /** MessageObject.selectReaction: how many reactions one person may put on it. */
    public static int maxReactions(MessageObject object) {
        int telegram = MessagesController.getInstance(object.currentAccount).getMaxUserReactionsCount();
        return telegram < MAX_REACTIONS && (isOpen(object) || SpiderTags.isTagged(object)) ? MAX_REACTIONS : telegram;
    }

    /** Whoever acts in a group in the name of the group or of a channel does not want to be named in a note. */
    static boolean isDisguised(int account, long dialogId) {
        MessagesController controller = MessagesController.getInstance(account);
        TLRPC.Chat chat = dialogId > 0 ? null : controller.getChat(-dialogId);
        if (chat == null || ChatObject.isChannelAndNotMegaGroup(chat)) {
            return false; // there a note names nobody anyway
        }
        TLRPC.Peer as = controller.getSendAsSelectedPeer(dialogId);
        return ChatObject.shouldSendAnonymously(chat) || as != null && MessageObject.getPeerId(as) != SpiderKeys.uidOf(account);
    }

    /** MessageObject.selectReaction: the reactions of this message are about to be changed on the screen. */
    public static void beforeChoice(MessageObject object) {
        try {
            if (object == null || object.messageOwner == null || !SpiderCircle.on(object.currentAccount)) {
                return;
            }
            String key = placeOf(object.currentAccount, dialogOf(object.messageOwner), idOf(object.messageOwner));
            synchronized (SpiderCircle.lock) {
                if (places.containsKey(key)) {
                    return; // what Telegram says is known, whatever stands on the screen
                }
            }
            About about = of(object.currentAccount, object.messageOwner);
            if (about == null) {
                return;
            }
            TLRPC.TL_messageReactions telegram = withoutOurs(object.messageOwner.reactions);
            if (object.messageOwner.reactions == null) {
                telegram.can_see_list = canSeeList(object.messageOwner);
            }
            synchronized (SpiderCircle.lock) {
                places.put(key, new Place(about, telegram));
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    /** Under which chat and number a reaction to this message is sent, see SendMessagesHelper.sendReaction. */
    private static long dialogOf(TLRPC.Message m) {
        return isCopyOfPost(m) ? DialogObject.getPeerDialogId(m.fwd_from.saved_from_peer) : MessageObject.getDialogId(m);
    }

    private static int idOf(TLRPC.Message m) {
        return isCopyOfPost(m) ? m.fwd_from.saved_from_msg_id : m.id;
    }

    /** The post above its comments stands for the one in the channel, for Telegram too. */
    private static boolean isCopyOfPost(TLRPC.Message m) {
        return m.isThreadMessage && m.fwd_from != null && m.fwd_from.saved_from_peer != null && m.fwd_from.saved_from_peer.channel_id != 0 && m.fwd_from.saved_from_msg_id != 0;
    }

    /** Spidergram.localAnswer: requests that are about something Telegram is not to know, or does not. */
    static TLObject answer(int account, TLObject request) {
        if (request instanceof TLRPC.TL_messages_sendReaction) {
            return react(account, (TLRPC.TL_messages_sendReaction) request);
        } else if (request instanceof TLRPC.TL_messages_getMessageReactionsList) {
            return listOf(account, (TLRPC.TL_messages_getMessageReactionsList) request);
        }
        return null;
    }

    /**
     * Telegram gets the reaction it takes from everybody (the one chosen last), and nothing if that is the one it has
     * already. The others become a note.
     */
    private static TLObject react(int account, TLRPC.TL_messages_sendReaction r) {
        long dialogId = DialogObject.getPeerDialogId(r.peer);
        long me = SpiderKeys.uidOf(account);
        Place place;
        synchronized (SpiderCircle.lock) {
            place = places.get(placeOf(account, dialogId, r.msg_id));
        }
        if (place == null || !SpiderCircle.on(me) || SpiderCircle.keysOf(me, false) == null) {
            return null;
        }
        ArrayList<TLRPC.Reaction> telegram = new ArrayList<>();
        ArrayList<TLRPC.Reaction> ours = new ArrayList<>();
        split(account, dialogId, r.reaction, telegram, ours);
        if (!ours.isEmpty() && isDisguised(account, dialogId)) {
            return null;
        }
        boolean said = say(me, place.about, REACTION, SpiderRelayCodec.packReactions(SpiderChanges.fromTelegram(ours)));
        if (!said && ours.isEmpty()) {
            return null; // as if there were no notes
        }
        if (said && !ours.isEmpty()) {
            SpiderNotesUi.explain(account, dialogId);
        }
        r.reaction.clear();
        r.reaction.addAll(telegram);
        r.flags = telegram.isEmpty() ? r.flags & ~1 : r.flags | 1;
        ArrayList<TLRPC.Reaction> has = new ArrayList<>();
        for (TLRPC.ReactionCount c : place.telegram.results) {
            if (c.chosen && !(c.reaction instanceof TLRPC.TL_reactionPaid)) {
                has.add(c.reaction);
            }
        }
        boolean same = has.size() == telegram.size();
        for (int i = 0; same && i < has.size(); i++) {
            same = SpiderChanges.same(has.get(i), telegram.get(i));
        }
        if (!same) {
            return null;
        }
        TL_update.TL_updateMessageReactions update = new TL_update.TL_updateMessageReactions();
        update.peer = MessagesController.getInstance(account).getPeer(dialogId);
        update.msg_id = r.msg_id;
        update.reactions = SpiderChanges.copy(place.telegram); // ours are added on the way
        TLRPC.TL_updates updates = new TLRPC.TL_updates();
        updates.updates.add(update);
        return updates;
    }

    /** What of a choice goes to Telegram and what into a note. */
    static void split(int account, long dialogId, List<TLRPC.Reaction> all, List<TLRPC.Reaction> telegram, List<TLRPC.Reaction> ours) {
        if (UserConfig.getInstance(account).isPremium()) {
            telegram.addAll(all);
            return;
        }
        int last = -1;
        for (int i = 0; i < all.size(); i++) {
            if (telegramTakes(account, dialogId, all.get(i))) {
                last = i;
            }
        }
        for (int i = 0; i < all.size(); i++) {
            (i == last ? telegram : ours).add(all.get(i));
        }
    }

    /** Whether Telegram takes this reaction in this chat from somebody without Premium. */
    private static boolean telegramTakes(int account, long dialogId, TLRPC.Reaction r) {
        TLRPC.ChatFull chat = dialogId < 0 ? MessagesController.getInstance(account).getChatFull(-dialogId) : null;
        TLRPC.ChatReactions allowed = chat == null ? null : chat.available_reactions;
        if (allowed instanceof TLRPC.TL_chatReactionsNone) {
            return false;
        }
        if (allowed instanceof TLRPC.TL_chatReactionsSome) {
            for (TLRPC.Reaction a : ((TLRPC.TL_chatReactionsSome) allowed).reactions) {
                if (SpiderChanges.same(a, r)) {
                    return true;
                }
            }
            return false;
        }
        if (!(r instanceof TLRPC.TL_reactionEmoji)) {
            return false;
        }
        TLRPC.TL_availableReaction known = MediaDataController.getInstance(account).getReactionsMap().get(((TLRPC.TL_reactionEmoji) r).emoticon);
        return known == null || !known.premium;
    }

    /** «Who has reacted», where Telegram has nothing to say. */
    private static TLObject listOf(int account, TLRPC.TL_messages_getMessageReactionsList r) {
        Place place;
        synchronized (SpiderCircle.lock) {
            place = places.get(placeOf(account, DialogObject.getPeerDialogId(r.peer), r.id));
        }
        if (place == null || !SpiderCircle.on(account) || (r.reaction == null ? !place.telegram.results.isEmpty() : SpiderChanges.countOf(place.telegram, r.reaction) != null)) {
            return null;
        }
        TLRPC.TL_messages_messageReactionsList out = new TLRPC.TL_messages_messageReactionsList();
        addTo(account, place, r.reaction, out);
        return out.reactions.isEmpty() ? null : out;
    }

    /** The windows that show who has reacted: Telegram has answered, and here are those it does not know of. */
    public static void addTo(int account, TLRPC.TL_messages_getMessageReactionsList r, TLObject answer) {
        if (!(answer instanceof TLRPC.TL_messages_messageReactionsList) || r.offset != null) {
            return;
        }
        try {
            if (SpiderChanges.addTo(account, DialogObject.getPeerDialogId(r.peer), r.id, r.reaction, (TLRPC.TL_messages_messageReactionsList) answer)) {
                return; // an encrypted message
            }
            Place place;
            synchronized (SpiderCircle.lock) {
                place = places.get(placeOf(account, DialogObject.getPeerDialogId(r.peer), r.id));
            }
            TLRPC.TL_messages_messageReactionsList list = (TLRPC.TL_messages_messageReactionsList) answer;
            for (TLRPC.MessagePeerReaction p : list.reactions) {
                if (isOurs(p)) {
                    return; // they are in it already
                }
            }
            if (place != null && SpiderCircle.on(account)) {
                addTo(account, place, r.reaction, list);
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    private static void addTo(int account, Place place, TLRPC.Reaction only, TLRPC.TL_messages_messageReactionsList list) {
        TLRPC.TL_messageReactions all = SpiderChanges.copy(place.telegram);
        addOurs(all, about(place.about), SpiderKeys.uidOf(account));
        HashSet<Long> people = new HashSet<>();
        for (TLRPC.User u : list.users) {
            people.add(u.id);
        }
        for (TLRPC.MessagePeerReaction p : all.recent_reactions) {
            if (!isOurs(p) || only != null && !SpiderChanges.same(p.reaction, only)) {
                continue;
            }
            list.count++;
            list.reactions.add(p);
            if (people.add(p.peer_id.user_id)) {
                TLRPC.User user = MessagesController.getInstance(account).getUser(p.peer_id.user_id);
                if (user != null) {
                    list.users.add(user);
                }
            }
        }
    }

    // ---- animated emoji ------------------------------------------------------------------------------------------

    private static short check(String text, int offset, int length) {
        return ByteBuffer.wrap(SpiderControl.sha256(text.substring(offset, offset + length).getBytes(StandardCharsets.UTF_8))).getShort();
    }

    private static int markOf(String text) {
        return ByteBuffer.wrap(SpiderControl.sha256(squeezed(text).getBytes(StandardCharsets.UTF_8))).getInt();
    }

    /** Where in this text which emoji are animated: all of them. */
    static byte[] packEmoji(String text, List<TLRPC.MessageEntity> emoji) {
        if (text == null) {
            text = "";
        }
        ByteBuffer b = ByteBuffer.allocate(EMOJI_HEAD + EMOJI_BYTES * Math.min(MAX_EMOJI, emoji.size()));
        b.putInt(markOf(text));
        for (TLRPC.MessageEntity e : emoji) {
            if (b.remaining() == 0) {
                break;
            }
            if (e instanceof TLRPC.TL_messageEntityCustomEmoji && e.offset >= 0 && e.offset < 0x10000 && e.length > 0 && e.length < 0x100 && e.offset + e.length <= text.length()) {
                b.putShort((short) e.offset).put((byte) e.length).putShort(check(text, e.offset, e.length)).putLong(((TLRPC.TL_messageEntityCustomEmoji) e).document_id);
            }
        }
        return Arrays.copyOf(b.array(), b.position());
    }

    /**
     * Puts the emoji of a note from that time into the message. If the note is about this very text, the message has no
     * others; if the text has been changed since, those are added that still fit. True if something has changed. The
     * list that the message had stays as it was: it may be in use.
     */
    static boolean putEmoji(TLRPC.Message m, byte[] data, int date) {
        if (data.length < EMOJI_HEAD) {
            return false;
        }
        String text = m.message == null ? "" : m.message;
        ByteBuffer b = ByteBuffer.wrap(data);
        boolean exact = b.getInt() == markOf(text) && m.edit_date <= date + 5;
        ArrayList<TLRPC.MessageEntity> emoji = new ArrayList<>();
        while (b.remaining() >= EMOJI_BYTES) {
            int offset = b.getShort() & 0xffff;
            int length = b.get() & 0xff;
            short check = b.getShort();
            long document = b.getLong();
            if (length == 0 || document == 0 || offset + length > text.length() || check(text, offset, length) != check || overlaps(emoji, offset, length)) {
                continue;
            }
            TLRPC.TL_messageEntityCustomEmoji e = new TLRPC.TL_messageEntityCustomEmoji();
            e.offset = offset;
            e.length = length;
            e.document_id = document;
            emoji.add(e);
        }
        ArrayList<TLRPC.MessageEntity> entities = new ArrayList<>();
        ArrayList<TLRPC.MessageEntity> before = new ArrayList<>();
        for (int i = 0; m.entities != null && i < m.entities.size(); i++) {
            TLRPC.MessageEntity e = m.entities.get(i);
            (e instanceof TLRPC.TL_messageEntityCustomEmoji ? before : entities).add(e);
        }
        if (!exact) {
            for (int i = emoji.size() - 1; i >= 0; i--) {
                if (overlaps(before, emoji.get(i).offset, emoji.get(i).length)) {
                    emoji.remove(i);
                }
            }
            emoji.addAll(before);
        }
        if (sameEmoji(before, emoji)) {
            return false;
        }
        entities.addAll(emoji);
        m.entities = entities;
        if (entities.isEmpty()) {
            m.flags &= ~TLRPC.MESSAGE_FLAG_HAS_ENTITIES;
        } else {
            m.flags |= TLRPC.MESSAGE_FLAG_HAS_ENTITIES;
        }
        return true;
    }

    private static boolean overlaps(List<TLRPC.MessageEntity> entities, int offset, int length) {
        for (TLRPC.MessageEntity e : entities) {
            if (e.offset < offset + length && e.offset + e.length > offset) {
                return true;
            }
        }
        return false;
    }

    private static boolean sameEmoji(List<TLRPC.MessageEntity> a, List<TLRPC.MessageEntity> b) {
        if (a.size() != b.size()) {
            return false;
        }
        HashSet<String> all = new HashSet<>();
        for (TLRPC.MessageEntity e : a) {
            all.add(e.offset + ":" + e.length + ":" + ((TLRPC.TL_messageEntityCustomEmoji) e).document_id);
        }
        for (TLRPC.MessageEntity e : b) {
            if (!all.contains(e.offset + ":" + e.length + ":" + ((TLRPC.TL_messageEntityCustomEmoji) e).document_id)) {
                return false;
            }
        }
        return true;
    }

    // ---- which chats ---------------------------------------------------------------------------------------------

    /** Whether a note can go with what this account writes in this chat: which emoji are animated, what effect it has. */
    static boolean carries(int account, long dialogId) {
        try {
            long me = SpiderKeys.uidOf(account);
            if (me == 0 || dialogId == 0 || dialogId == me || DialogObject.isEncryptedDialog(dialogId) || UserConfig.getInstance(account).isPremium() || !SpiderCircle.on(me)) {
                return false;
            }
            MessagesController controller = MessagesController.getInstance(account);
            if (dialogId > 0) {
                TLRPC.User user = controller.getUser(dialogId);
                return user != null && !user.bot && !UserObject.isService(dialogId) && !UserObject.isReplyUser(dialogId);
            }
            TLRPC.Chat chat = controller.getChat(-dialogId);
            // The author of a post is not to be known, so nobody could say what is in it.
            return chat != null && !ChatObject.isChannelAndNotMegaGroup(chat) && !ChatObject.isMonoForum(chat) && !isDisguised(account, dialogId);
        } catch (Throwable e) {
            FileLog.e(e);
            return false;
        }
    }

    /** SpiderCircle: whether to look for news more often. */
    static boolean isChatWithNotesOpen() {
        return SpiderNotesUi.isChatWithNotesOpen();
    }
}
