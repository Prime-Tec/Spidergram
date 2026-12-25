/*
 * Spidergram: end-to-end encryption for chosen Telegram group chats.
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram;

import android.content.Context;
import android.content.SharedPreferences;
import android.text.TextUtils;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.SerializedData;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ChatActivity;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Files that do not fit into one message of Telegram (2000 MB, 4000 MB with Premium), in encrypted chats.
 *
 * Such a file goes as an album of up to ten files, each an encrypted piece of it with a key of its own.
 * Which piece it is is told inside the encrypted text ({@link SpiderExtras}). The other phone puts every
 * piece it has decrypted straight into its place, so there is never a second copy of the file; once all
 * of them are there, each row of the album opens the whole file. Builds that do not know pieces show them
 * as files called name.001, name.002..., which any archiver can join.
 *
 * Nothing is cut on the sender's phone either: the upload reads its piece out of the file itself. The app
 * uploads by path, so every piece has a small note in the cache folder that says where it is to be read.
 *
 * Pieces are always encrypted: into a chat without a key such a file cannot be sent at all.
 */
public final class SpiderParts {

    /** As many files as an album can have. */
    static final int MAX_PARTS = 10;
    private static final long MAX_TOTAL = (8L << 30) * MAX_PARTS;
    private static final int FORMAT = 1;
    private static final int ID_BYTES = 16;
    private static final int PACKED_BYTES = 3 + ID_BYTES + 16;
    private static final String MARK = "spdr3:";
    private static final String NOTE = "spdr_";
    private static final String NOTE_END = ".piece";
    private static final String NONE = ".none";
    /** Added to the name of a file as long as pieces are missing. */
    private static final String UNFINISHED = ".part";

    /** Tests cannot send gigabytes: a smaller limit than Telegram's, 0 in the app. */
    static long limitForTests;

    private SpiderParts() {
    }

    // ---- what a piece says of itself ------------------------------------------------------------------

    static final class Part {
        /** The same in every piece of a file. */
        byte[] id;
        int index;
        int count;
        /** Where the piece begins, and how long the whole file is. */
        long offset;
        long total;
        /** The whole file among those of this phone, null until it is known who sent it where. */
        String local;

        byte[] pack() {
            return ByteBuffer.allocate(PACKED_BYTES).put((byte) FORMAT).put((byte) index).put((byte) count).put(id).putLong(offset).putLong(total).array();
        }

        /** Null unless it can be true. */
        static Part unpack(byte[] bytes) {
            if (bytes == null || bytes.length < PACKED_BYTES || bytes[0] != FORMAT) {
                return null;
            }
            ByteBuffer b = ByteBuffer.wrap(bytes, 1, PACKED_BYTES - 1);
            Part p = new Part();
            p.index = b.get();
            p.count = b.get();
            p.id = new byte[ID_BYTES];
            b.get(p.id);
            p.offset = b.getLong();
            p.total = b.getLong();
            return p.count < 2 || p.count > MAX_PARTS || p.index < 0 || p.index >= p.count || p.offset < 0 || p.total <= p.offset || p.total > MAX_TOTAL ? null : p;
        }
    }

    /** Descriptor.unpack: a piece as it came. Null (then it is a file like any other) if it does not fit the file. */
    static Part of(SpiderMedia.Descriptor d, Part p) {
        if (p == null || d.kind != SpiderMedia.KIND_DOCUMENT || d.realSize >= 0 || d.plainSize <= 0 || d.plainSize > p.total - p.offset) {
            return null;
        }
        ArrayList<TLRPC.DocumentAttribute> name = new ArrayList<>();
        for (TLRPC.DocumentAttribute a : d.attributes) {
            if (a instanceof TLRPC.TL_documentAttributeFilename) {
                name.add(a); // a piece is no video or song, whatever its sender says
            }
        }
        d.attributes = named(name, p, false);
        d.mime = SpiderMedia.CONTAINER_MIME;
        d.preview = null;
        return p;
    }

    /**
     * Spidergram.applyDecrypted: which file of this phone does the piece belong to? A sender cannot reach into
     * somebody else's file by repeating its number: who sent it and where are a part of the answer.
     */
    static void accept(SpiderMedia.Descriptor d, long ownerUid, long dialogId, long senderId) {
        if (d.part != null && ownerUid != 0) {
            byte[] hash = SpiderControl.sha256("spidergram/piece".getBytes(StandardCharsets.US_ASCII),
                    ByteBuffer.allocate(16).putLong(dialogId).putLong(senderId).array(), d.part.id);
            d.part.local = ownerUid + "_" + SpiderControl.toHex(Arrays.copyOf(hash, ID_BYTES));
        }
    }

    /** What is added to the name of a piece for builds that do not know pieces. */
    private static String ending(Part p) {
        return String.format(Locale.US, ".%03d", p.index + 1);
    }

    /** The attributes with the number of the piece added to the file's name, or taken off it. */
    static ArrayList<TLRPC.DocumentAttribute> named(ArrayList<TLRPC.DocumentAttribute> attributes, Part p, boolean add) {
        ArrayList<TLRPC.DocumentAttribute> out = new ArrayList<>(attributes);
        for (int i = 0; i < out.size(); i++) {
            if (out.get(i) instanceof TLRPC.TL_documentAttributeFilename) {
                String name = out.get(i).file_name == null ? "" : out.get(i).file_name;
                if (add || name.endsWith(ending(p))) {
                    TLRPC.TL_documentAttributeFilename a = new TLRPC.TL_documentAttributeFilename();
                    a.file_name = add ? name + ending(p) : name.substring(0, name.length() - ending(p).length());
                    out.set(i, a);
                }
            }
        }
        return out;
    }

    // ---- the mark on a document -----------------------------------------------------------------------

    /** Kept with the document (also in the app's database): a thumb that is none. */
    static void mark(TLRPC.Document document, Part p) {
        if (document == null || p == null || of(document) != null) {
            return;
        }
        TLRPC.TL_photoSizeEmpty mark = new TLRPC.TL_photoSizeEmpty();
        mark.type = MARK + SpiderControl.toHex(p.pack()) + (p.local == null ? "" : ":" + p.local);
        mark.location = new TLRPC.TL_fileLocationUnavailable();
        document.thumbs.add(mark);
        document.flags |= 1;
    }

    static boolean isMark(TLRPC.PhotoSize s) {
        return s instanceof TLRPC.TL_photoSizeEmpty && s.type != null && s.type.startsWith(MARK);
    }

    /** Null if the document is no piece of a larger file. Cheap for everything that is not ours. */
    static Part of(TLRPC.Document document) {
        for (int i = document == null || document.thumbs == null ? -1 : document.thumbs.size() - 1; i >= 0; i--) {
            TLRPC.PhotoSize s = document.thumbs.get(i);
            if (isMark(s)) {
                int end = s.type.indexOf(':', MARK.length());
                Part p = Part.unpack(SpiderRelay.fromHex(s.type.substring(MARK.length(), end < 0 ? s.type.length() : end)));
                if (p != null && end >= 0) {
                    p.local = s.type.substring(end + 1);
                }
                return p;
            }
        }
        return null;
    }

    public static boolean isPart(TLRPC.Document document) {
        return of(document) != null;
    }

    /** ImageLoader: what was downloaded belongs to a message with a piece: a file with holes is nothing for the gallery. */
    public static boolean isPartOf(Object parent) {
        return parent instanceof MessageObject && isPart(((MessageObject) parent).getDocument());
    }

    /** What is written under the name of a piece instead of its size, null for an ordinary file. */
    public static String label(TLRPC.Document document) {
        Part p = of(document);
        return p == null ? null : String.format(SpiderStrings.PART_LABEL, p.index + 1, p.count, AndroidUtilities.formatFileSize(p.total));
    }

    // ---- sending: notes about the pieces ----------------------------------------------------------------

    /** A piece of a file of this phone that is to be sent. */
    public static final class Piece {
        public final File source;
        public final String name;
        public final long offset;
        public final long length;
        final Part part;

        private Piece(File source, String name, long length, Part part) {
            this.source = source;
            this.name = name;
            this.offset = part.offset;
            this.length = length;
            this.part = part;
        }

        /** What the upload reads. */
        public SpiderFile.Encryptor encryptor(byte[] key) throws java.io.IOException {
            if (source.length() != part.total) {
                throw new java.io.IOException("the file has changed");
            }
            return new SpiderFile.Encryptor(source, offset, length, key);
        }
    }

    private static final ConcurrentHashMap<String, Piece> pieces = new ConcurrentHashMap<>();

    private static File cache() {
        return FileLoader.getDirectory(FileLoader.MEDIA_DIR_CACHE);
    }

    private static long limit(int account) {
        return limitForTests > 0 ? limitForTests : UserConfig.getInstance(account).isPremium() ? FileLoader.DEFAULT_MAX_FILE_SIZE_PREMIUM : FileLoader.DEFAULT_MAX_FILE_SIZE;
    }

    /** As below, for a message that answers these. */
    public static boolean needed(int account, long dialogId, MessageObject replyTo, MessageObject topic, long size) {
        return needed(account, dialogId, SpiderMedia.topicOf(replyTo, topic), size);
    }

    public static ArrayList<String> cut(int account, long dialogId, MessageObject replyTo, MessageObject topic, File file) {
        return cut(account, dialogId, SpiderMedia.topicOf(replyTo, topic), file);
    }

    /** A file of this size does not fit into one message, but can go to this (encrypted) chat in pieces. */
    public static boolean needed(int account, long dialogId, long topicId, long size) {
        return size > 0 && !DialogObject.isEncryptedDialog(dialogId) && SpiderFile.encryptedLength(size) > limit(account)
                && size <= SpiderFile.largestFor(limit(account)) * MAX_PARTS && Spidergram.isEncrypted(account, dialogId, topicId);
    }

    /** The paths of the notes to send instead of this file, null if it is to be sent as it is. */
    static ArrayList<String> cut(int account, long dialogId, long topicId, File file) {
        final long total = file.length();
        if (!needed(account, dialogId, topicId, total) || piece(file.getAbsolutePath()) != null) {
            return null;
        }
        final long size = SpiderFile.largestFor(limit(account));
        final byte[] id = SpiderCrypto.randomBytes(ID_BYTES);
        final ArrayList<String> paths = new ArrayList<>();
        try {
            for (int i = 0, count = (int) ((total + size - 1) / size); i < count; i++) {
                Part p = new Part();
                p.id = id;
                p.index = i;
                p.count = count;
                p.offset = i * size;
                p.total = total;
                Piece piece = new Piece(file.getAbsoluteFile(), file.getName(), Math.min(size, total - p.offset), p);
                File note = new File(cache(), NOTE + SpiderControl.toHex(id) + "_" + i + NOTE_END);
                try (DataOutputStream out = new DataOutputStream(new FileOutputStream(note))) {
                    out.writeUTF(piece.source.getPath());
                    out.writeUTF(piece.name);
                    out.writeLong(piece.length);
                    out.write(p.pack());
                }
                pieces.put(note.getAbsolutePath(), piece);
                paths.add(note.getAbsolutePath());
            }
        } catch (Exception e) {
            FileLog.e(e);
            for (String path : paths) {
                forget(path);
            }
            return null;
        }
        if (!SpiderCaps.everybodyHas(SpiderKeys.uidOf(account), dialogId, SpiderCaps.PARTS)) {
            Spidergram.toast(SpiderStrings.PARTS_OLD_APP);
        }
        return paths;
    }

    /** The document of the message that carries this piece. */
    public static TLRPC.TL_document document(int account, String path) {
        Piece piece = piece(path);
        if (piece == null) {
            return null;
        }
        TLRPC.TL_document d = new TLRPC.TL_document();
        d.date = ConnectionsManager.getInstance(account).getCurrentTime();
        d.file_reference = new byte[0];
        d.mime_type = SpiderMedia.CONTAINER_MIME;
        d.size = piece.length;
        TLRPC.TL_documentAttributeFilename name = new TLRPC.TL_documentAttributeFilename();
        name.file_name = piece.name;
        d.attributes.add(name);
        mark(d, piece.part);
        return d;
    }

    /** Whether this is the path of a note of ours: such a file itself is never uploaded, even if it cannot be read. */
    public static boolean isNote(String path) {
        if (path == null || !path.endsWith(NOTE_END)) {
            return false;
        }
        File note = new File(path);
        return note.getName().startsWith(NOTE) && cache().equals(note.getParentFile());
    }

    /** The piece this path stands for, null for an ordinary file. */
    public static Piece piece(String path) {
        if (!isNote(path)) {
            return null;
        }
        File note = new File(path);
        Piece known = pieces.get(path);
        if (known != null || !note.isFile()) {
            return known;
        }
        try (DataInputStream in = new DataInputStream(new FileInputStream(note))) { // the app was closed in between
            File source = new File(in.readUTF());
            String name = in.readUTF();
            long length = in.readLong();
            byte[] packed = new byte[PACKED_BYTES];
            in.readFully(packed);
            Part p = Part.unpack(packed);
            if (p == null || length <= 0 || length > p.total - p.offset) {
                return null;
            }
            known = new Piece(source, name, length, p);
            pieces.put(path, known);
            return known;
        } catch (Exception e) {
            FileLog.e(e);
            return null;
        }
    }

    /** SendMessagesHelper: a piece is on the server. Its row keeps the file it was cut from, which stays where it is. */
    public static void onSent(MessageObject mine, TLRPC.Message sent) {
        final String path = mine.messageOwner.attachPath;
        final Piece piece = piece(path);
        final String source = piece != null ? piece.source.getPath() : path == null || isNote(path) ? "" : path;
        mine.messageOwner.attachPath = source;
        mine.attachPathExists = !source.isEmpty() && new File(source).exists();
        mine.mediaExists = false;
        sent.attachPath = source;
        sent.message = mine.messageOwner.message;
        forget(path);
    }

    /** The piece has been sent, or will never be. */
    public static void forget(String path) {
        if (isNote(path)) {
            pieces.remove(path);
            //noinspection ResultOfMethodCallIgnored
            new File(path).delete();
        }
    }

    // ---- receiving: the whole file ----------------------------------------------------------------------

    private static final class Whole {
        int count;
        long total;
        /** Bit by bit: the pieces that are in their place. */
        int here;
        /** The file, with a name of its own as long as pieces are missing. */
        String path;

        boolean ready() {
            return here == (1 << count) - 1;
        }
    }

    private static final Object takeLock = new Object();
    private static final HashMap<String, Whole> wholes = new HashMap<>();
    /** What the app calls the downloads of the pieces (they are told when the file is ready). */
    private static final HashMap<String, String[]> downloads = new HashMap<>();

    private static SharedPreferences prefs() {
        return ApplicationLoader.applicationContext.getSharedPreferences("spider_parts", Context.MODE_PRIVATE);
    }

    static void forgetAccount(long ownerUid) {
        for (String key : new ArrayList<>(prefs().getAll().keySet())) {
            if (key.startsWith(ownerUid + "_")) {
                drop(key);
            }
        }
    }

    /** Null if no piece of it is here (any more). */
    private static Whole whole(Part p) {
        if (p == null || p.local == null) {
            return null;
        }
        synchronized (wholes) {
            Whole w = stored(p.local);
            if (w == null) {
                return null;
            }
            File f = new File(w.path);
            if (w.count != p.count || w.total != p.total || !f.isFile() || f.length() != w.total) {
                drop(p.local); // cleaned away, or another file under the same number
                return null;
            }
            return w;
        }
    }

    private static Whole stored(String local) {
        Whole w = wholes.get(local);
        if (w == null) {
            String[] s = prefs().getString(local, "").split("\\|", 4);
            if (s.length == 4) {
                try {
                    w = new Whole();
                    w.count = Integer.parseInt(s[0]);
                    w.total = Long.parseLong(s[1]);
                    w.here = Integer.parseInt(s[2]);
                    w.path = s[3];
                    wholes.put(local, w);
                } catch (NumberFormatException e) {
                    w = null;
                }
            }
        }
        return w;
    }

    private static void save(Part p, Whole w) {
        synchronized (wholes) {
            wholes.put(p.local, w);
            prefs().edit().putString(p.local, w.count + "|" + w.total + "|" + w.here + "|" + w.path).apply();
        }
    }

    /** FileLoader.getPathToAttach: a piece has no file, only the whole has one, once it is complete. Null for an ordinary document. */
    public static File file(TLRPC.Document document) {
        Part p = of(document);
        if (p == null || p.local == null) {
            return null;
        }
        if (document.id != 0) {
            synchronized (downloads) {
                String[] names = downloads.get(p.local);
                if (names == null) {
                    downloads.put(p.local, names = new String[MAX_PARTS]);
                }
                names[p.index] = FileLoader.getAttachFileName(document);
            }
        }
        Whole w = whole(p);
        return w != null && w.ready() ? new File(w.path) : new File(cache(), NOTE + p.local + NONE);
    }

    /** FileLoader.deleteFiles: the messages are gone; so is what there was of the file (see {@link #file}). */
    public static void onDeleted(File file) {
        String name = file.getName();
        if (name.startsWith(NOTE) && name.endsWith(NONE) && cache().equals(file.getParentFile())) {
            drop(name.substring(NOTE.length(), name.length() - NONE.length()));
        }
    }

    /** Forgets a file that is not complete, and deletes it. */
    private static void drop(String local) {
        synchronized (wholes) {
            Whole w = stored(local);
            wholes.remove(local);
            if (w != null) {
                prefs().edit().remove(local).apply();
                if (!w.ready()) {
                    //noinspection ResultOfMethodCallIgnored
                    new File(w.path).delete();
                }
            }
        }
    }

    /** The whole file, null as long as pieces are missing (or if the document is no piece). */
    private static File ready(Part p) {
        Whole w = whole(p);
        return w != null && w.ready() ? new File(w.path) : null;
    }

    /** FileLoadOperation: the file this piece is in already, complete or not. Null if it is still to be downloaded. */
    public static File holder(TLRPC.Document document) {
        Part p = of(document);
        Whole w = whole(p);
        return w != null && (w.here >> p.index & 1) != 0 ? new File(w.path) : null;
    }

    /** MessageObject: this piece is on the phone, nothing is left to download for its row. */
    public static boolean isHere(TLRPC.Document document) {
        return holder(document) != null;
    }

    /**
     * FileLoadOperation: this piece has been downloaded; it is decrypted into its place in the whole file, which is
     * returned. Throws if it is not authentic: then it does not count as here, whatever has been written.
     */
    public static File take(int account, TLRPC.Document document, File cipher, SpiderMedia.FileKey key) throws Exception {
        final Part p = of(document);
        if (p == null || p.local == null || key == null || !key.usable() || cipher.length() != key.cipherSize || key.plainSize > p.total - p.offset) {
            throw new SpiderFile.AuthenticationException("no such piece");
        }
        synchronized (takeLock) { // the pieces of a file come two at a time
            Whole w = whole(p);
            if (w == null) {
                w = begin(p, nameOf(document));
            }
            final int bit = 1 << p.index;
            if ((w.here & bit) != 0) {
                return new File(w.path);
            }
            File file = new File(w.path);
            SpiderFile.decryptInto(cipher, file, p.offset, key.key, key.plainSize);
            final boolean last = (w.here | bit) == (1 << w.count) - 1;
            synchronized (wholes) { // nobody may look for the file while it is given its name
                if (last) {
                    File named = free(file.getParentFile(), nameOf(document));
                    if (file.renameTo(named)) {
                        file = named;
                    }
                }
                w.here |= bit;
                w.path = file.getAbsolutePath();
                save(p, w);
            }
            if (last) {
                tell(account, p, file);
            }
            return file;
        }
    }

    /** An empty file for the pieces to come. */
    private static Whole begin(Part p, String name) throws Exception {
        Exception last = null;
        for (int type : new int[]{FileLoader.MEDIA_DIR_FILES, FileLoader.MEDIA_DIR_DOCUMENT, FileLoader.MEDIA_DIR_CACHE}) {
            File dir = FileLoader.getDirectory(type);
            if (dir == null || !dir.isDirectory() && !dir.mkdirs()) {
                continue;
            }
            File f = free(dir, name + UNFINISHED);
            try (RandomAccessFile file = new RandomAccessFile(f, "rw")) {
                file.setLength(p.total); // takes no space yet; a memory card may refuse a file of this size
                Whole w = new Whole();
                w.count = p.count;
                w.total = p.total;
                w.path = f.getAbsolutePath();
                save(p, w);
                return w;
            } catch (Exception e) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
                last = e;
            }
        }
        throw last != null ? last : new java.io.IOException("no folder for files");
    }

    /** All rows of the album learn that their file is there now, also those whose download was stopped too late. */
    private static void tell(int account, Part p, File file) {
        final String[] names;
        synchronized (downloads) {
            names = downloads.get(p.local);
        }
        AndroidUtilities.runOnUIThread(() -> {
            for (int i = 0; names != null && i < names.length; i++) {
                if (names[i] != null) {
                    NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.fileLoaded, names[i], file);
                }
            }
        });
    }

    private static String nameOf(TLRPC.Document document) {
        String name = FileLoader.fixFileName(FileLoader.getDocumentFileName(document));
        if (TextUtils.isEmpty(name) || name.startsWith(".")) {
            name = "file" + (name == null || name.startsWith("..") ? "" : name);
        }
        if (name.length() > 80) {
            int dot = name.lastIndexOf('.');
            name = dot > name.length() - 12 ? name.substring(0, 68) + name.substring(dot) : name.substring(0, 80);
        }
        return name;
    }

    /** A file that is not there yet: «name.mkv», «name (1).mkv»... */
    private static File free(File dir, String name) {
        int dot = name.lastIndexOf('.');
        String ending = dot > 0 ? name.substring(dot) : "";
        String start = name.substring(0, name.length() - ending.length());
        File f = new File(dir, name);
        for (int i = 1; f.exists(); i++) {
            f = new File(dir, start + " (" + i + ")" + ending);
        }
        return f;
    }

    // ---- the rows of the album --------------------------------------------------------------------------

    /** All pieces of the file this message carries one of, as far as they are in this album. */
    private static ArrayList<MessageObject> all(MessageObject message, MessageObject.GroupedMessages group) {
        ArrayList<MessageObject> out = new ArrayList<>();
        Part p = message == null ? null : of(message.getDocument());
        if (p != null) {
            for (int i = 0; group != null && i < group.messages.size(); i++) {
                MessageObject m = group.messages.get(i);
                Part other = of(m.getDocument());
                if (other != null && Arrays.equals(other.id, p.id)) {
                    out.add(m);
                }
            }
            if (out.isEmpty()) {
                out.add(message);
            }
        }
        return out;
    }

    /** ChatMessageCell: a piece is about to be downloaded. False (after a word) if there is no room for the file. */
    public static boolean hasRoom(MessageObject message, MessageObject.GroupedMessages group) {
        Part p = message == null ? null : of(message.getDocument());
        if (p == null || p.local == null) {
            return true;
        }
        try {
            long missing = 0;
            long largest = 0;
            for (MessageObject m : all(message, group)) {
                TLRPC.Document d = m.getDocument();
                if (!isHere(d)) {
                    missing += d.size;
                    largest = Math.max(largest, d.size);
                }
            }
            // A piece is there twice for a moment: as it came and in its place.
            long lacking = missing + largest - cache().getUsableSpace();
            if (lacking > 0) {
                Spidergram.toast(String.format(SpiderStrings.PARTS_NO_ROOM, AndroidUtilities.formatFileSize(lacking)));
                return false;
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
        return true;
    }

    /** ChatMessageCell: a piece is being downloaded, the rest of the file comes with it. */
    public static void loadOthers(int account, MessageObject message, MessageObject.GroupedMessages group) {
        for (MessageObject m : all(message, group)) {
            TLRPC.Document d = m.getDocument();
            if (m != message && !m.attachPathExists && !isHere(d)) {
                m.putInDownloadsStore = true;
                m.loadingCancelled = false;
                FileLoader.getInstance(account).loadFile(d, m, FileLoader.PRIORITY_NORMAL_UP, 0);
                // Its row shows the arrow until the download has its turn: this makes it look again.
                NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.fileLoadProgressChanged, FileLoader.getAttachFileName(d), 0L, d.size);
            }
        }
    }

    /** ChatMessageCell: the download of a piece was cancelled: without it the others are of no use. */
    public static void cancelOthers(int account, MessageObject message, MessageObject.GroupedMessages group) {
        for (MessageObject m : all(message, group)) {
            if (m != message && !isHere(m.getDocument())) {
                m.loadingCancelled = true;
                FileLoader.getInstance(account).cancelLoadFile(m.getDocument());
                // Nobody tells its row, which would go on showing the cross.
                NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.fileLoadFailed, FileLoader.getAttachFileName(m.getDocument()), 1);
            }
        }
    }

    /** The file of this message is to be opened. True (after a word) if it is a piece of one that is not complete. */
    public static boolean waits(MessageObject message) {
        if (message != null && isNote(message.messageOwner.attachPath)) {
            return true; // still being sent: what is at this path is not for reading
        }
        Part p = message == null ? null : of(message.getDocument());
        if (p == null || p.local == null || !TextUtils.isEmpty(message.messageOwner.attachPath) && new File(message.messageOwner.attachPath).exists() || ready(p) != null) {
            return false;
        }
        Whole w = whole(p);
        Spidergram.toast(String.format(SpiderStrings.PARTS_WAITING, w == null ? 0 : Integer.bitCount(w.here), p.count));
        return true;
    }

    /** ChatMessageCell: such a file was tapped in its chat: what is missing of it is downloaded. */
    public static boolean waits(int account, MessageObject message, MessageObject.GroupedMessages group) {
        if (!waits(message)) {
            return false;
        }
        if (hasRoom(message, group)) {
            loadOthers(account, message, group);
        }
        return true;
    }

    /** MediaController: the messages whose files are to be copied into the downloads folder: a file in pieces once, when it is complete. */
    public static ArrayList<MessageObject> toSave(int account, ArrayList<MessageObject> messages) {
        boolean any = false;
        for (int i = 0; messages != null && i < messages.size(); i++) {
            any |= isPart(messages.get(i).getDocument());
        }
        if (!any) {
            return messages;
        }
        final ArrayList<MessageObject> out = new ArrayList<>();
        final HashSet<String> files = new HashSet<>();
        for (MessageObject m : messages) {
            if (isPart(m.getDocument())) {
                MessageObject.GroupedMessages group = new MessageObject.GroupedMessages();
                group.messages.addAll(messages);
                if (!files.add(fileOf(m)) || waits(account, m, group)) {
                    continue;
                }
            }
            out.add(m);
        }
        return out;
    }

    /** Which file of which album this is a piece of. */
    private static String fileOf(MessageObject m) {
        Part p = of(m.getDocument());
        return SpiderControl.toHex(p.id) + ":" + m.getDialogId() + ":" + (m.getId() - p.index);
    }

    /**
     * SpiderForward: a piece alone is of no use, so the others of its file go with it, in their order.
     * Into a chat without encryption none can go.
     */
    static ArrayList<MessageObject> toForward(int account, ArrayList<MessageObject> messages, boolean sealed) {
        boolean any = false;
        for (MessageObject m : messages) {
            any |= m != null && isPart(m.getDocument());
        }
        if (!any) {
            return messages;
        }
        if (!sealed) {
            Spidergram.toast(SpiderStrings.PARTS_ONLY_SEALED);
        }
        final ArrayList<MessageObject> out = new ArrayList<>();
        final HashSet<String> files = new HashSet<>();
        for (MessageObject m : messages) {
            Part p = m == null ? null : of(m.getDocument());
            if (p == null) {
                out.add(m);
            } else if (sealed && files.add(fileOf(m))) {
                for (int i = 0; i < p.count; i++) {
                    MessageObject other = i == p.index ? m : sibling(account, messages, m, p, m.getId() - p.index + i);
                    if (other != null) {
                        out.add(other);
                    }
                }
            }
        }
        return out;
    }

    /** The messages of an album have numbers in a row: another piece of the same file, chosen as well or from the app's database. */
    private static MessageObject sibling(int account, ArrayList<MessageObject> messages, MessageObject m, Part p, int id) {
        for (MessageObject o : messages) {
            if (o != null && o.getId() == id && o.getDialogId() == m.getDialogId()) {
                return isSame(o.getDocument(), p) ? o : null;
            }
        }
        TLRPC.Message found = id == 0 || (id > 0) != (m.getId() > 0) ? null : MessagesStorage.getInstance(account).getMessage(m.getDialogId(), id);
        if (found == null || !isSame(MessageObject.getDocument(found), p)) {
            return null;
        }
        found.dialog_id = m.getDialogId();
        return new MessageObject(account, found, false, true);
    }

    private static boolean isSame(TLRPC.Document document, Part p) {
        Part other = of(document);
        return other != null && Arrays.equals(other.id, p.id);
    }

    /** SpiderForward: the complete file of this piece if it is on this phone. Null otherwise, and for an ordinary file. */
    static String pathOf(MessageObject m) {
        Part p = of(m.getDocument());
        if (p == null) {
            return null;
        }
        String own = m.messageOwner.attachPath;
        if (!TextUtils.isEmpty(own) && !isNote(own) && new File(own).exists()) {
            return own;
        }
        File f = ready(p);
        return f == null ? null : f.getPath();
    }

    /** SpiderForward: a piece in another chat belongs to another file of this phone: the messages must not share the document. */
    static TLRPC.TL_document copyOf(TLRPC.TL_document document) {
        if (!isPart(document)) {
            return document;
        }
        SerializedData out = new SerializedData(document.getObjectSize());
        document.serializeToStream(out);
        SerializedData in = new SerializedData(out.toByteArray());
        TLRPC.Document copy = TLRPC.Document.TLdeserialize(in, in.readInt32(false), false);
        out.cleanup();
        in.cleanup();
        return copy instanceof TLRPC.TL_document ? (TLRPC.TL_document) copy : document;
    }

    /** ChatAttachAlertDocumentLayout: whether a file that is too large for one message can be chosen here. */
    public static boolean canPick(BaseFragment fragment, MessageObject editing, long size) {
        if (editing != null || !(fragment instanceof ChatActivity)) {
            return false;
        }
        ChatActivity chat = (ChatActivity) fragment;
        return needed(chat.getCurrentAccount(), chat.getDialogId(), chat.getTopicId(), size);
    }

    /** ChatActivity: the messages to cancel when the sending of this one is cancelled: all pieces of its file. */
    public static ArrayList<MessageObject> toCancel(MessageObject message, MessageObject.GroupedMessages group) {
        ArrayList<MessageObject> out = all(message, group);
        if (out.isEmpty()) {
            out.add(message);
        }
        return out;
    }
}
