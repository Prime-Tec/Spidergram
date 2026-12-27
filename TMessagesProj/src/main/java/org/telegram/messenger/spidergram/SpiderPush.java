/*
 * Spidergram: end-to-end encryption for chosen Telegram group chats.
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.PowerManager;
import android.util.Base64;
import android.util.Log;

import org.json.JSONObject;
import org.telegram.SQLite.SQLiteCursor;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.NotificationsController;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.NativeByteBuffer;
import org.telegram.tgnet.TLRPC;

import java.math.BigInteger;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Push notifications without Telegram's own Firebase project.
 *
 * Telegram's servers reach Android phones through Google only for the official app. Any client may
 * instead subscribe to Web Push (account.registerDevice, token_type 10): Telegram then POSTs an
 * encrypted push to an https address of the client's choosing. That address is our relay (see
 * relay/ in the repository), which turns every push into an empty, high-priority message of
 * Spidergram's own Firebase project. Nothing of the push body leaves the relay: Google only learns
 * "wake up", and the app then fetches the new messages over its normal MTProto connection, decrypts
 * them and shows the notification as usual.
 *
 * Encrypted messages ring like ordinary ones (chat mute works as usual; key-exchange messages stay
 * silent). While the chat's (or forum topic's) lock is closed, notifications hide the message text
 * and attachments; when the lock is open, decrypted messages show as usual.
 */
public final class SpiderPush {

    private static final String TAG = "SpiderPush";

    /** Telegram's Web Push token type (core.telegram.org/api/push-updates). */
    public static final int TOKEN_TYPE_WEB = 10;
    /** The relay; the Firebase token of this install goes after the last slash. */
    static final String RELAY = "https://spidergram-push.spidergram.workers.dev/p/";
    /** Data key of the relay's wake-up message. */
    private static final String WAKE_KEY = "spw";

    private static final String PREFS = "spidergram_push";

    private SpiderPush() {
    }

    // ---- registration ----------------------------------------------------------------------------

    /**
     * The token for account.registerDevice: our relay as the push address, plus the P-256 key and
     * auth secret that Web Push requires (Telegram refuses a subscription without valid ones).
     */
    public static String webPushToken(String firebaseToken) {
        try {
            JSONObject keys = new JSONObject();
            String[] k = keys();
            keys.put("p256dh", k[0]);
            keys.put("auth", k[1]);
            JSONObject token = new JSONObject();
            token.put("endpoint", RELAY + firebaseToken);
            token.put("keys", keys);
            return token.toString();
        } catch (Exception e) {
            Log.e(TAG, "web push token", e);
            return null;
        }
    }

    public static void onRegistered(int account, TLRPC.TL_error error) {
        if (error == null) {
            Log.i(TAG, "account " + account + ": web push registered");
        } else {
            Log.w(TAG, "account " + account + ": web push refused: " + error.code + " " + error.text);
        }
    }

    /** {public key as an uncompressed P-256 point, auth secret}, both base64url; made once per install. */
    private static synchronized String[] keys() throws Exception {
        SharedPreferences prefs = ApplicationLoader.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String p256dh = prefs.getString("p256dh", null);
        String auth = prefs.getString("auth", null);
        if (p256dh == null || auth == null) {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
            generator.initialize(new ECGenParameterSpec("secp256r1"));
            KeyPair pair = generator.generateKeyPair();
            ECPublicKey pub = (ECPublicKey) pair.getPublic();
            byte[] point = new byte[65];
            point[0] = 0x04;
            fixed32(pub.getW().getAffineX(), point, 1);
            fixed32(pub.getW().getAffineY(), point, 33);
            byte[] secret = new byte[16];
            new SecureRandom().nextBytes(secret);
            p256dh = b64(point);
            auth = b64(secret);
            // The private key is kept for a possible later switch to reading the push body itself.
            prefs.edit()
                    .putString("p256dh", p256dh)
                    .putString("auth", auth)
                    .putString("private", b64(pair.getPrivate().getEncoded()))
                    .apply();
        }
        return new String[]{p256dh, auth};
    }

    private static void fixed32(BigInteger value, byte[] out, int offset) {
        byte[] raw = value.toByteArray();
        int skip = Math.max(0, raw.length - 32);
        int length = raw.length - skip;
        System.arraycopy(raw, skip, out, offset + 32 - length, length);
    }

    private static String b64(byte[] data) {
        return Base64.encodeToString(data, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
    }

    // ---- receiving -------------------------------------------------------------------------------

    public static boolean isWake(Map<String, String> data) {
        return data != null && data.containsKey(WAKE_KEY);
    }

    private static final long WAKE_LOCK_MS = 16_000;
    private static PowerManager.WakeLock wakeLock;

    private static synchronized void acquireWakeLock() {
        try {
            if (wakeLock == null && ApplicationLoader.applicationContext != null) {
                PowerManager pm = (PowerManager) ApplicationLoader.applicationContext.getSystemService(Context.POWER_SERVICE);
                if (pm != null) {
                    wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "spidergram:push_wake");
                    wakeLock.setReferenceCounted(false);
                }
            }
            if (wakeLock != null) {
                wakeLock.acquire(WAKE_LOCK_MS);
            }
        } catch (Throwable e) {
            Log.w(TAG, "wakelock acquire", e);
        }
    }

    static synchronized void releaseWakeLock() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) {
                wakeLock.release();
            }
        } catch (Throwable e) {
            Log.w(TAG, "wakelock release", e);
        }
    }

    /**
     * What the official app does with a push it cannot read: keep the process alive (KeepAliveJob,
     * up to a minute or until updates arrive) and reconnect every account, which fetches what was missed.
     */
    public static void onWake() {
        Log.i(TAG, "wake");
        acquireWakeLock();
        boolean handoff = false;
        try {
            final CountDownLatch init = new CountDownLatch(1);
            final boolean[] hasRelay = new boolean[1];
            AndroidUtilities.runOnUIThread(() -> {
                try {
                    ApplicationLoader.postInitApplication();
                    for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
                        if (UserConfig.getInstance(a).isClientActivated()) {
                            ConnectionsManager.onInternalPushReceived(a);
                            ConnectionsManager.getInstance(a).resumeNetworkMaybe();
                        }
                    }
                    hasRelay[0] = SpiderKeys.hasAny() && ApplicationLoader.mainInterfacePaused;
                    SpiderRelay.onPush(); // the push may be about a message in the backup channel
                } finally {
                    init.countDown();
                }
            });
            init.await(5, TimeUnit.SECONDS);
            handoff = hasRelay[0];
        } catch (Throwable e) {
            Log.w(TAG, "wake", e);
        } finally {
            if (!handoff) {
                releaseWakeLock();
            }
        }
    }

    // ---- encrypted messages in notifications -----------------------------------------------------

    /** Messages seen encrypted on the wire in this run (control messages included), newest last. */
    private static final Map<String, Boolean> seenEncrypted = new LinkedHashMap<String, Boolean>(256, 0.75f, false) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
            return size() > 4000;
        }
    };

    static void noteEncrypted(long ownerUid, long dialogId, int messageId) {
        if (ownerUid == 0 || dialogId == 0 || messageId <= 0) {
            return;
        }
        synchronized (seenEncrypted) {
            seenEncrypted.put(ownerUid + ":" + dialogId + ":" + messageId, Boolean.TRUE);
        }
    }

    private static boolean arrivedEncrypted(MessageObject messageObject) {
        int account = messageObject.currentAccount;
        long uid = SpiderKeys.uidOf(account);
        long dialogId = messageObject.getDialogId();
        int id = messageObject.getId();
        synchronized (seenEncrypted) {
            if (uid != 0 && seenEncrypted.containsKey(uid + ":" + dialogId + ":" + id)) {
                return true;
            }
        }
        return SpiderMarks.isEncrypted(account, dialogId, id) || SpiderCodec.looksEncrypted(messageObject.messageOwner.message) || isControlLine(messageObject.messageOwner.message);
    }

    /** Key-exchange messages (ANNOUNCE/KEYS/VOUCH/REJECT) and expired-key notices: never ring. */
    private static boolean isControl(MessageObject messageObject) {
        String text = messageObject.messageOwner.message;
        return SpiderCodec.kind(text) == SpiderCodec.CONTROL || isControlLine(text);
    }

    /** True for an encrypted message that must not ring (key exchange or a Telegram duplicate of a mailbox copy). */
    public static boolean isSilent(MessageObject messageObject) {
        if (messageObject == null || messageObject.messageOwner == null || !arrivedEncrypted(messageObject)) {
            return false;
        }
        long uid = SpiderKeys.uidOf(messageObject.currentAccount);
        return isControl(messageObject) || SpiderRelay.cameBefore(uid, messageObject.getDialogId(), messageObject.getId());
    }

    /** True when notifications for this encrypted message must hide sender name, chat title, avatar, and preview (including watches). */
    public static boolean hidesIdentity(MessageObject messageObject) {
        if (messageObject == null || messageObject.messageOwner == null || !arrivedEncrypted(messageObject)) {
            return false;
        }
        int account = messageObject.currentAccount;
        long dialogId = messageObject.getDialogId();
        return SpiderSecurityPrefs.notifyMode(account, dialogId) == SpiderSecurityPrefs.NOTIFY_NOTHING;
    }

    /**
     * What a notification says instead of an encrypted message according to A5 settings:
     * - NOTIFY_NAME_AND_TEXT (default): null (shows sender name + decrypted text, unless unread/ciphertext or passcode lock)
     * - NOTIFY_NAME_ONLY: "🔒 Шифрованное сообщение" (with sender/chat name)
     * - NOTIFY_NOTHING: "Новое сообщение" (with name, chat title, avatar and preview hidden)
     */
    public static String textOf(MessageObject messageObject) {
        if (messageObject == null || messageObject.messageOwner == null || !arrivedEncrypted(messageObject)) {
            return null;
        }
        long dialogId = messageObject.getDialogId();
        int account = messageObject.currentAccount;
        long me = UserConfig.getInstance(account).getClientUserId();
        int mode = SpiderSecurityPrefs.notifyMode(account, dialogId);
        if (mode == SpiderSecurityPrefs.NOTIFY_NOTHING) {
            return SpiderStrings.NOTIFY_NOTHING_TEXT;
        }
        boolean unreadable = SpiderCodec.looksEncrypted(messageObject.messageOwner.message)
                || (messageObject.caption != null && SpiderCodec.looksEncrypted(messageObject.caption.toString()))
                || isControl(messageObject);
        if (unreadable) {
            return SpiderStrings.NOTIFY_TEXT;
        }
        if (mode == SpiderSecurityPrefs.NOTIFY_NAME_AND_TEXT) {
            // App passcode lock is already enforced by NotificationsController before textOf() is called.
            return null;
        }
        // NOTIFY_NAME_ONLY: hide text when chat/topic is encrypted
        boolean forum = MessagesController.getInstance(account).isForum(messageObject);
        long topicId = MessageObject.getTopicId(account, messageObject.messageOwner, forum);
        long source = SpiderForward.sourceOf(me, dialogId, messageObject.getId());
        boolean locked = source != dialogId ? Spidergram.isEncrypted(account, source) : Spidergram.isEncrypted(account, dialogId, topicId);
        if (!locked) {
            return null;
        }
        if (!messageObject.messageOwner.mentioned) {
            return SpiderStrings.NOTIFY_TEXT;
        }
        return SpiderMentions.names(messageObject.messageOwner, me) ? SpiderStrings.NOTIFY_TEXT_TAG : SpiderStrings.NOTIFY_TEXT_REPLY;
    }

    /**
     * NotificationsController (notificationsQueue): loads a forum topic title from SQLite on a cold
     * start from a push, before TopicsController has loaded the chat's topics into memory.
     */
    public static TLRPC.TL_forumTopic loadTopicSync(int account, long chatId, long topicId) {
        if (chatId <= 0 || topicId <= 0) {
            return null;
        }
        final TLRPC.TL_forumTopic[] out = new TLRPC.TL_forumTopic[1];
        final CountDownLatch done = new CountDownLatch(1);
        final MessagesStorage storage = MessagesStorage.getInstance(account);
        storage.getStorageQueue().postRunnable(() -> {
            SQLiteCursor cursor = null;
            try {
                cursor = storage.getDatabase().queryFinalized("SELECT data FROM topics WHERE did = " + (-chatId) + " AND topic_id = " + topicId + " LIMIT 1");
                if (cursor.next()) {
                    NativeByteBuffer data = cursor.byteBufferValue(0);
                    if (data != null) {
                        out[0] = TLRPC.TL_forumTopic.TLdeserialize(data, data.readInt32(false), false);
                        data.reuse();
                    }
                }
            } catch (Throwable e) {
                FileLog.e(e);
            } finally {
                if (cursor != null) {
                    cursor.dispose();
                }
                done.countDown();
            }
        });
        try {
            done.await(3, TimeUnit.SECONDS);
        } catch (InterruptedException ignore) {
        }
        return out[0];
    }

    /** SpiderRelay: these messages of the backup channel have been read, their notifications go. */
    static void silence(int account, long dialogId, java.util.ArrayList<Integer> ids) {
        TLRPC.Chat chat = dialogId < 0 ? org.telegram.messenger.MessagesController.getInstance(account).getChat(-dialogId) : null;
        androidx.collection.LongSparseArray<java.util.ArrayList<Integer>> gone = new androidx.collection.LongSparseArray<>();
        gone.put(org.telegram.messenger.ChatObject.isChannel(chat) ? dialogId : 0, ids);
        NotificationsController.getInstance(account).removeDeletedMessagesFromNotifications(gone, false);
    }

    /** SpiderRelay (UI thread): a new message came over the backup channel. */
    static void ring(int account, TLRPC.Message message) {
        try {
            NotificationsController.getInstance(account).processSpiderMessage(new MessageObject(account, message, false, false));
        } catch (Throwable e) {
            org.telegram.messenger.FileLog.e(e);
        }
    }

    /** The readable line a key-exchange message turns into, e.g. "🔑 Spidergram: ...", read back from the database. */
    private static boolean isControlLine(String text) {
        if (text == null || text.length() > 600) {
            return false;
        }
        int at = text.indexOf(" Spidergram: ");
        return at >= 0 && at <= 3;
    }
}
