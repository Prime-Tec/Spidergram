package org.telegram.messenger.spidergram;

import org.telegram.SQLite.SQLiteCursor;
import org.telegram.SQLite.SQLiteDatabase;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MediaDataController;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.SendMessagesHelper;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.NativeByteBuffer;
import org.telegram.tgnet.SerializedData;
import org.telegram.tgnet.TLRPC;

import java.io.File;
import java.io.FileOutputStream;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Saved GIFs without a limit. Telegram keeps the newest 200 and forgets the oldest one for every new one; what it
 * forgets stays on this phone, together with its file: Telegram gives no fresh link to a file it has forgotten, so such
 * a GIF is sent as a new file.
 */
public final class SpiderGifs {

    private static final String DIR = "spider_gifs";
    /** Rows of the table of saved GIFs: Telegram's own order is numbered from 1, what was used on this phone has a date. */
    private static final int REAL_DATE = 1_000_000;
    private static final int LOAD_AT_ONCE = 10;

    private static final class Kept {
        final TLRPC.Document document;
        int date;

        Kept(TLRPC.Document document, int date) {
            this.document = document;
            this.date = date;
        }
    }

    private static final class Box {
        final long userId;
        final File dir;
        final HashMap<Long, Kept> kept = new HashMap<>();

        Box(long userId) {
            this.userId = userId;
            dir = new File(new File(ApplicationLoader.getFilesDirFixed(), DIR), Long.toString(userId));
        }

        File file(long id) {
            return new File(dir, id + ".mp4");
        }

        File card(long id) {
            return new File(dir, id + ".gif");
        }
    }

    private static final Box[] boxes = new Box[UserConfig.MAX_ACCOUNT_COUNT];
    /** Files that are being sent as new ones -> the forgotten GIF they belong to. */
    private static final ConcurrentHashMap<String, Long> uploads = new ConcurrentHashMap<>();

    private SpiderGifs() {
    }

    // ---- the list -----------------------------------------------------------------------------------------------------------

    /** The saved GIFs of the local table and after them those Telegram has forgotten. Not on the UI thread. */
    public static ArrayList<TLRPC.Document> withKept(int account, ArrayList<TLRPC.Document> saved) {
        Box box = load(account);
        if (box == null) {
            return saved;
        }
        ArrayList<TLRPC.Document> out = merge(box, saved);
        fill(account, box);
        return out;
    }

    /**
     * Telegram's list has come and is about to replace the table: keeps what was pushed out of it.
     * On the storage queue; returns the whole list to show.
     */
    public static ArrayList<TLRPC.Document> afterSync(int account, SQLiteDatabase database, ArrayList<TLRPC.Document> server) {
        Box box = load(account);
        if (box == null) {
            return server;
        }
        try {
            ArrayList<Long> ids = new ArrayList<>();
            ArrayList<Integer> dates = new ArrayList<>();
            HashMap<Long, TLRPC.Document> documents = new HashMap<>();
            SQLiteCursor cursor = database.queryFinalized("SELECT document, date FROM web_recent_v3 WHERE type = 2");
            while (cursor.next()) {
                NativeByteBuffer data = cursor.byteBufferValue(0);
                if (data == null) {
                    continue;
                }
                TLRPC.Document document = TLRPC.Document.TLdeserialize(data, data.readInt32(false), false);
                data.reuse();
                if (document instanceof TLRPC.TL_document) {
                    ids.add(document.id);
                    dates.add(cursor.intValue(1));
                    documents.put(document.id, document);
                }
            }
            cursor.dispose();
            ArrayList<Long> there = new ArrayList<>();
            for (TLRPC.Document document : server) {
                there.add(document.id);
                drop(box, document.id);
            }
            final int limit = limit(account);
            ArrayList<Long> pushed = pushedOut(ids, dates, there, limit);
            final int now = (int) (System.currentTimeMillis() / 1000);
            // the one that was newest there is the newest here
            Collections.sort(pushed, (a, b) -> Integer.compare(dates.get(ids.indexOf(b)), dates.get(ids.indexOf(a))));
            for (int i = 0; i < pushed.size(); i++) {
                keep(box, documents.get(pushed.get(i)), now - i);
            }
            if (server.size() >= limit - LOAD_AT_ONCE && ApplicationLoader.isConnectedToWiFi()) {
                // The next to be forgotten: their files must be here by then.
                for (int i = Math.max(0, server.size() - LOAD_AT_ONCE); i < server.size(); i++) {
                    TLRPC.Document document = server.get(i);
                    if (!cached(account, document).exists()) {
                        AndroidUtilities.runOnUIThread(() -> FileLoader.getInstance(account).loadFile(document, "gif", FileLoader.PRIORITY_LOW, 0));
                    }
                }
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
        ArrayList<TLRPC.Document> out = merge(box, server);
        fill(account, box);
        return out;
    }

    /**
     * Which GIFs that are not in Telegram's list any more were pushed out by newer ones, and not deleted on another device:
     * those that were older than the last one that is still there, and those that were only used on this phone.
     * {@code server}: Telegram's list, the newest first.
     */
    static ArrayList<Long> pushedOut(ArrayList<Long> ids, ArrayList<Integer> dates, List<Long> server, int limit) {
        int oldest = Integer.MAX_VALUE;
        for (int i = server.size() - 1; i >= 0; i--) { // from the end: what was used again elsewhere has moved up and says nothing
            int at = ids.indexOf(server.get(i));
            if (at >= 0 && dates.get(at) < REAL_DATE) {
                oldest = dates.get(at);
                break;
            }
        }
        final HashSet<Long> there = new HashSet<>(server);
        final boolean full = server.size() >= limit * 3 / 4; // some may be missing: files that Telegram has blocked
        ArrayList<Long> out = new ArrayList<>();
        for (int i = 0; i < ids.size(); i++) {
            if (!there.contains(ids.get(i)) && (dates.get(i) >= REAL_DATE || full && dates.get(i) < oldest)) {
                out.add(ids.get(i));
            }
        }
        return out;
    }

    private static int limit(int account) {
        MessagesController controller = MessagesController.getInstance(account);
        return UserConfig.getInstance(account).isPremium() ? controller.config.savedGifsLimitPremium.get() : controller.config.savedGifsLimitDefault.get();
    }

    private static ArrayList<TLRPC.Document> merge(Box box, ArrayList<TLRPC.Document> saved) {
        HashSet<Long> there = new HashSet<>();
        for (TLRPC.Document document : saved) {
            there.add(document.id);
        }
        ArrayList<Kept> kept = new ArrayList<>();
        synchronized (boxes) {
            for (Kept k : box.kept.values()) {
                if (!there.contains(k.document.id)) {
                    kept.add(k);
                }
            }
        }
        Collections.sort(kept, (a, b) -> Integer.compare(b.date, a.date));
        ArrayList<TLRPC.Document> out = new ArrayList<>(saved);
        for (Kept k : kept) {
            out.add(k.document);
        }
        return out;
    }

    /** What Telegram knows of this list: only this may go into the hash it compares with its own. */
    public static ArrayList<TLRPC.Document> known(int account, ArrayList<TLRPC.Document> gifs) {
        ArrayList<TLRPC.Document> out = new ArrayList<>();
        for (TLRPC.Document document : gifs) {
            if (document != null && !isKept(account, document.id)) {
                out.add(document);
            }
        }
        return out;
    }

    /** It was used again. */
    public static void onUsed(int account, long id, int date) {
        if (isKept(account, id)) {
            MessagesStorage.getInstance(account).getStorageQueue().postRunnable(() -> {
                Box box = load(account);
                Kept k = box == null ? null : get(box, id);
                if (k != null) {
                    k.date = date;
                    writeCard(box, k);
                }
            });
        }
    }

    /** Deleted by hand; true: it was only on this phone, Telegram need not hear of it. */
    public static boolean onRemoved(int account, long id) {
        if (!isKept(account, id)) {
            return false;
        }
        MessagesStorage.getInstance(account).getStorageQueue().postRunnable(() -> {
            Box box = load(account);
            if (box != null) {
                drop(box, id);
            }
        });
        return true;
    }

    public static boolean isKept(int account, long id) {
        synchronized (boxes) {
            Box box = account < 0 || account >= boxes.length ? null : boxes[account];
            return box != null && box.userId == UserConfig.getInstance(account).getClientUserId() && box.kept.containsKey(id);
        }
    }

    // ---- files --------------------------------------------------------------------------------------------------------------

    private static File cached(int account, TLRPC.Document document) {
        return FileLoader.getInstance(account).getPathToAttach(document, null, false, false);
    }

    /** Puts the file of a forgotten GIF back into the cache if it was cleaned from there: everything looks for it there. */
    public static File restore(int account, TLRPC.Document document) {
        if (document == null || !isKept(account, document.id)) {
            return null;
        }
        File cached = cached(account, document);
        if (!cached.exists()) {
            File own;
            synchronized (boxes) {
                own = boxes[account].file(document.id);
            }
            if (!own.exists() || !copy(own, cached)) {
                return null;
            }
        }
        return cached;
    }

    private static boolean copy(File from, File to) {
        File tmp = new File(to.getPath() + ".spider");
        try {
            return AndroidUtilities.copyFile(from, tmp) && tmp.length() == from.length() && tmp.renameTo(to);
        } catch (Throwable e) {
            FileLog.e(e);
            return false;
        } finally {
            tmp.delete();
        }
    }

    /** Takes the files that are still missing out of the cache, or asks Telegram for them while the link may still be good. */
    private static void fill(int account, Box box) {
        ArrayList<TLRPC.Document> missing = new ArrayList<>();
        synchronized (boxes) {
            for (Kept k : box.kept.values()) {
                if (!box.file(k.document.id).exists()) {
                    missing.add(k.document);
                }
            }
        }
        int loading = 0;
        for (TLRPC.Document document : missing) {
            File cached = cached(account, document);
            if (cached.exists()) {
                copy(cached, box.file(document.id));
            } else if (loading++ < LOAD_AT_ONCE) {
                AndroidUtilities.runOnUIThread(() -> FileLoader.getInstance(account).loadFile(document, "gif", FileLoader.PRIORITY_LOW, 0));
            }
        }
    }

    // ---- sending ------------------------------------------------------------------------------------------------------------

    /** A forgotten GIF goes into an ordinary chat: as a new file. (Encrypted chats encrypt the file from the cache as always.) */
    public static void beforeSend(int account, SendMessagesHelper.SendMessageParams params) {
        if (params == null || params.document == null || params.path != null || params.retryMessageObject != null || !isKept(account, params.document.id)) {
            return;
        }
        File file = restore(account, params.document);
        if (file == null || DialogObject.isEncryptedDialog(params.peer)) {
            return; // without the file only the old link is left, it may still work
        }
        TLRPC.TL_document fresh = new TLRPC.TL_document();
        fresh.file_reference = new byte[0];
        fresh.date = (int) (System.currentTimeMillis() / 1000);
        fresh.mime_type = params.document.mime_type;
        fresh.size = file.length();
        fresh.attributes.addAll(params.document.attributes);
        for (TLRPC.PhotoSize size : params.document.thumbs) {
            if (size instanceof TLRPC.TL_photoStrippedSize) {
                fresh.thumbs.add(size);
                fresh.flags |= 1;
            }
        }
        uploads.put(file.getAbsolutePath(), params.document.id);
        params.document = fresh;
        params.path = file.getAbsolutePath();
    }

    /** It was sent as a new file and Telegram saves what is sent: the new one takes the place of the old one here. */
    public static void onSent(int account, String path, TLRPC.Document sent) {
        final Long old = path == null ? null : uploads.remove(path);
        if (old == null || sent == null || sent.id == old) {
            return;
        }
        MediaDataController.getInstance(account).spiderForgetGif(old);
        MessagesStorage.getInstance(account).getStorageQueue().postRunnable(() -> {
            Box box = load(account);
            Kept k = box == null ? null : get(box, old);
            if (k == null) {
                return;
            }
            box.file(old).renameTo(box.file(sent.id));
            keep(box, sent, (int) (System.currentTimeMillis() / 1000)); // until it is in Telegram's list
            drop(box, old);
        });
    }

    // ---- the box ------------------------------------------------------------------------------------------------------------

    private static Kept get(Box box, long id) {
        synchronized (boxes) {
            return box.kept.get(id);
        }
    }

    private static Box load(int account) {
        final long userId = UserConfig.getInstance(account).getClientUserId();
        if (userId == 0) {
            return null;
        }
        synchronized (boxes) {
            if (boxes[account] != null && boxes[account].userId == userId) {
                return boxes[account];
            }
        }
        Box box = new Box(userId);
        File[] files = box.dir.listFiles();
        if (files != null) {
            for (File f : files) {
                if (!f.getName().endsWith(".gif")) {
                    continue;
                }
                try (RandomAccessFile in = new RandomAccessFile(f, "r")) {
                    byte[] bytes = new byte[(int) in.length()];
                    in.readFully(bytes);
                    SerializedData data = new SerializedData(bytes);
                    int date = data.readInt32(true);
                    TLRPC.Document document = TLRPC.Document.TLdeserialize(data, data.readInt32(true), true);
                    if (document != null) {
                        box.kept.put(document.id, new Kept(document, date));
                    }
                } catch (Throwable e) {
                    FileLog.e(e);
                }
            }
        }
        synchronized (boxes) {
            if (boxes[account] == null || boxes[account].userId != userId) {
                boxes[account] = box;
            }
            return boxes[account];
        }
    }

    private static void keep(Box box, TLRPC.Document document, int date) {
        if (document == null) {
            return;
        }
        Kept k = new Kept(document, date);
        if (writeCard(box, k)) {
            synchronized (boxes) {
                box.kept.put(document.id, k);
            }
        }
    }

    private static boolean writeCard(Box box, Kept k) {
        box.dir.mkdirs();
        File card = box.card(k.document.id), tmp = new File(card.getPath() + ".tmp");
        try {
            SerializedData data = new SerializedData();
            data.writeInt32(k.date);
            k.document.serializeToStream(data);
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(data.toByteArray());
            }
            return tmp.renameTo(card);
        } catch (Throwable e) {
            FileLog.e(e);
            return false;
        } finally {
            tmp.delete();
        }
    }

    private static void drop(Box box, long id) {
        synchronized (boxes) {
            if (box.kept.remove(id) == null) {
                return;
            }
        }
        box.card(id).delete();
        box.file(id).delete();
    }

    static void forgetAccount(long userId) {
        synchronized (boxes) {
            for (int i = 0; i < boxes.length; i++) {
                if (boxes[i] != null && boxes[i].userId == userId) {
                    boxes[i] = null;
                }
            }
        }
        File[] files = new Box(userId).dir.listFiles();
        if (files != null) {
            for (File f : files) {
                f.delete();
            }
        }
    }
}
