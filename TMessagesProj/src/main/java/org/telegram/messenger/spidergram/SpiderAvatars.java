/*
 * Spidergram: end-to-end encryption for chosen Telegram group chats.
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram;

import android.content.Context;
import android.content.SharedPreferences;

import org.telegram.SQLite.SQLiteCursor;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.ImageReceiver;
import org.telegram.messenger.LiteMode;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.NativeByteBuffer;
import org.telegram.tgnet.TLRPC;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Avatars that move. In the chat list and next to messages Telegram plays only those of people with Premium. Everybody
 * may see the videos of the others as well, but they are in the full profile of a person, which the app knows only
 * after it has been opened. So it is looked up here, on this phone first and then from Telegram: about one person after
 * another, and never about many, or Telegram would stop answering for a while. What it has answered stays on the phone.
 *
 * Nobody gets here if videos do not play by themselves (Settings, Power Saving), which is also so on a low battery.
 */
public final class SpiderAvatars {

    /** Between two questions to Telegram. */
    static final long GAP_MS = 3_000;
    /** So many of them in a row, and then one more in this time. */
    static final int AT_ONCE = 30;
    static final long ONE_MORE_MS = 180_000;
    /** People who have been shown and whom Telegram is still to be asked about; whoever came before them is forgotten. */
    static final int MAX_WAITING = 20;
    private static final int MAX_KNOWN = 1_000;

    private static final String PREFS = "spider_avatars";

    /** What is known about the avatar of one person. */
    private static final class Avatar {
        /** Which avatar this is about; with a new one all of it starts anew. */
        final long photoId;
        /** With the video in it, ready to be played. Null: this phone does not have it. */
        TLRPC.Photo photo;
        /** The phone is still looking. */
        boolean searching = true;
        /** Telegram has been asked, it is not asked twice. */
        boolean asked;
        /** Where it is shown now. */
        final ArrayList<WeakReference<ImageReceiver>> shown = new ArrayList<>();

        Avatar(long photoId) {
            this.photoId = photoId;
        }
    }

    private static final class Question {
        final int account;
        final TLRPC.User user;

        Question(int account, TLRPC.User user) {
            this.account = account;
            this.user = user;
        }
    }

    private static final Object lock = new Object();

    /** By account and person. */
    private static final LinkedHashMap<String, Avatar> avatars = new LinkedHashMap<String, Avatar>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Avatar> eldest) {
            return size() > MAX_KNOWN;
        }
    };

    /** The one shown last is asked about first. */
    private static final LinkedHashMap<String, Question> waiting = new LinkedHashMap<>();
    private static boolean scheduled;
    private static final Runnable next = SpiderAvatars::askNext;

    private SpiderAvatars() {
    }

    /** ImageReceiver: whether the avatar of this person has a video. */
    public static boolean moves(TLRPC.User user) {
        return user != null && user.photo != null && user.photo.has_video && user.photo.photo_id != 0;
    }

    /**
     * ImageReceiver: the photo with the video of this avatar. Null if it is not known here, or not yet. The receiver
     * hears of it when it is ({@link ImageReceiver#onSpiderAvatar}).
     */
    public static TLRPC.Photo photo(final int account, final TLRPC.User user, ImageReceiver receiver) {
        TLRPC.Photo photo = current(user, MessagesController.getInstance(account).getUserFull(user.id));
        if (photo != null) {
            return photo;
        }
        final String key = keyOf(account, user);
        final long photoId = user.photo.photo_id;
        synchronized (lock) {
            Avatar a = avatars.get(key);
            if (a != null && a.photoId == photoId) {
                if (a.photo == null && a.searching) {
                    addTo(a.shown, receiver);
                } else if (a.photo == null && !a.asked) {
                    ask(key, new Question(account, user));
                }
                return a.photo;
            }
            a = new Avatar(photoId);
            addTo(a.shown, receiver);
            avatars.put(key, a);
        }
        MessagesStorage.getInstance(account).getStorageQueue().postRunnable(() -> {
            TLRPC.Photo stored = null;
            try {
                stored = current(user, stored(account, user.id));
                if (stored != null && !isHere(account, stored)) {
                    stored = null; // what is needed to load it may be too old by now
                }
            } catch (Throwable e) {
                FileLog.e(e);
            }
            onStored(key, new Question(account, user), photoId, stored);
        });
        return null;
    }

    private static String keyOf(int account, TLRPC.User user) {
        return SpiderKeys.uidOf(account) + "_" + user.id;
    }

    private static void addTo(ArrayList<WeakReference<ImageReceiver>> list, ImageReceiver receiver) {
        for (Iterator<WeakReference<ImageReceiver>> i = list.iterator(); i.hasNext(); ) {
            ImageReceiver r = i.next().get();
            if (r == receiver) {
                return;
            } else if (r == null) {
                i.remove();
            }
        }
        list.add(new WeakReference<>(receiver));
    }

    /** The photo out of the full profile that is the avatar now, if it has a video. */
    private static TLRPC.Photo current(TLRPC.User user, TLRPC.UserFull full) {
        if (full != null) {
            for (TLRPC.Photo p : new TLRPC.Photo[]{full.personal_photo, full.profile_photo, full.fallback_photo}) {
                if (p != null && p.id == user.photo.photo_id && p.video_sizes != null && !p.video_sizes.isEmpty()) {
                    return p;
                }
            }
        }
        return null;
    }

    /** The full profile as Telegram has sent it some day. Storage queue. */
    private static TLRPC.UserFull stored(int account, long userId) throws Exception {
        SQLiteCursor cursor = MessagesStorage.getInstance(account).getDatabase().queryFinalized("SELECT info FROM user_settings WHERE uid = " + userId);
        try {
            NativeByteBuffer data = cursor.next() ? cursor.byteBufferValue(0) : null;
            if (data == null) {
                return null;
            }
            TLRPC.UserFull full = TLRPC.UserFull.TLdeserialize(data, data.readInt32(false), false);
            data.reuse();
            return full;
        } finally {
            cursor.dispose();
        }
    }

    /** Whether nothing has to be loaded for it: the video is here, or the avatar is made of a sticker. */
    private static boolean isHere(int account, TLRPC.Photo photo) {
        if (FileLoader.getVectorMarkupVideoSize(photo) != null) {
            return true;
        }
        TLRPC.VideoSize video = small(photo);
        return video != null && FileLoader.getInstance(account).getPathToAttach(video, true).exists();
    }

    /** The one ImageReceiver takes. */
    public static TLRPC.VideoSize small(TLRPC.Photo photo) {
        TLRPC.VideoSize video = FileLoader.getClosestVideoSizeWithSize(photo.video_sizes, 100);
        for (TLRPC.VideoSize v : photo.video_sizes) {
            if ("p".equals(v.type)) {
                video = v;
            }
        }
        return video;
    }

    private static void onStored(String key, Question about, long photoId, TLRPC.Photo photo) {
        final ArrayList<WeakReference<ImageReceiver>> shown;
        synchronized (lock) {
            Avatar a = avatars.get(key);
            if (a == null || a.photoId != photoId) {
                return;
            }
            a.searching = false;
            a.photo = photo;
            shown = new ArrayList<>(a.shown);
            a.shown.clear();
            if (photo == null) {
                ask(key, about);
                return;
            }
        }
        AndroidUtilities.runOnUIThread(() -> {
            for (WeakReference<ImageReceiver> r : shown) {
                ImageReceiver receiver = r.get();
                if (receiver != null) {
                    receiver.onSpiderAvatar();
                }
            }
        });
    }

    // ---- Telegram ------------------------------------------------------------------------------------------------

    /** Caller holds the lock. */
    private static void ask(String key, Question about) {
        waiting.remove(key);
        waiting.put(key, about);
        if (waiting.size() > MAX_WAITING) {
            Iterator<String> i = waiting.keySet().iterator();
            i.next();
            i.remove(); // it is asked about when it is shown again
        }
        schedule(500);
    }

    /** Caller holds the lock. */
    private static void schedule(long delayMs) {
        if (!scheduled) {
            scheduled = true;
            AndroidUtilities.runOnUIThread(next, delayMs);
        }
    }

    private static void askNext() {
        Question about = null;
        synchronized (lock) {
            scheduled = false;
            if (waiting.isEmpty()) {
                return;
            }
            if (ApplicationLoader.mainInterfacePaused || !LiteMode.isEnabled(LiteMode.FLAG_AUTOPLAY_VIDEOS)) {
                waiting.clear(); // whoever is shown later comes again
                return;
            }
            String key = null;
            for (String k : waiting.keySet()) {
                key = k;
            }
            about = waiting.get(key);
            if (ApplicationLoader.isRoaming() || ConnectionsManager.getInstance(about.account).getConnectionState() != ConnectionsManager.ConnectionStateConnected) {
                schedule(GAP_MS * 5);
                return;
            }
            long wait = take(System.currentTimeMillis());
            if (wait > 0) {
                schedule(wait);
                return;
            }
            waiting.remove(key);
            Avatar a = avatars.get(key);
            if (a != null) {
                a.asked = true;
            }
            if (!waiting.isEmpty()) {
                schedule(GAP_MS);
            }
        }
        // The cells hear of the answer from MessagesController, as they do about people with Premium.
        MessagesController controller = MessagesController.getInstance(about.account);
        controller.loadFullUser(about.user, 0, controller.getUserFull(about.user.id) != null);
    }

    /** 0 if one more question is all right now, else how long to wait. The count survives a restart. Caller holds the lock. */
    private static long take(long now) {
        SharedPreferences prefs = ApplicationLoader.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        long at = prefs.getLong("at", 0); // the time when all of them are there again
        long most = AT_ONCE * ONE_MORE_MS;
        if (at < now || at > now + most) { // the latter: the clock has been set back
            at = now;
        }
        if (at + ONE_MORE_MS > now + most) {
            return at + ONE_MORE_MS - now - most;
        }
        prefs.edit().putLong("at", at + ONE_MORE_MS).apply();
        return 0;
    }

    static void forgetAccount(long uid) {
        synchronized (lock) {
            for (Iterator<String> i = avatars.keySet().iterator(); i.hasNext(); ) {
                if (i.next().startsWith(uid + "_")) {
                    i.remove();
                }
            }
            for (Iterator<String> i = waiting.keySet().iterator(); i.hasNext(); ) {
                if (i.next().startsWith(uid + "_")) {
                    i.remove();
                }
            }
        }
    }
}
