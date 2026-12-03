/*
 * Spidergram: end-to-end encryption for chosen Telegram group chats.
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Base64;
import android.util.Log;

import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.NotificationsController;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLRPC;

import java.math.BigInteger;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.util.LinkedHashMap;
import java.util.Map;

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
 * Messages that arrived encrypted ring only if they are about this person (a tag, an answer), and
 * their text never gets into a notification, see {@link #notifyMode}.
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

    /**
     * What the official app does with a push it cannot read: keep the process alive (KeepAliveJob,
     * up to a minute or until updates arrive) and reconnect every account, which fetches what was missed.
     */
    public static void onWake() {
        Log.i(TAG, "wake");
        AndroidUtilities.runOnUIThread(() -> {
            ApplicationLoader.postInitApplication();
            for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
                if (UserConfig.getInstance(a).isClientActivated()) {
                    ConnectionsManager.onInternalPushReceived(a);
                    ConnectionsManager.getInstance(a).resumeNetworkMaybe();
                }
            }
            SpiderRelay.onPush(); // the push may be about a message in the backup channel
        });
    }

    // ---- encrypted messages in notifications -----------------------------------------------------

    /** No encrypted message rings. */
    public static final int NOTIFY_NEVER = 0;
    /** Those that tag this person or answer them ring. */
    public static final int NOTIFY_ABOUT_ME = 1;
    /** All of them ring. */
    public static final int NOTIFY_ALL = 2;
    private static final String PREF_NOTIFY = "encrypted";
    private static volatile int notifyMode = -1;

    /** Which encrypted messages ring. Whatever is chosen, a notification never shows what they say. */
    public static int notifyMode() {
        int mode = notifyMode;
        if (mode < 0) {
            if (ApplicationLoader.applicationContext == null) {
                return NOTIFY_ABOUT_ME;
            }
            mode = ApplicationLoader.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(PREF_NOTIFY, NOTIFY_ABOUT_ME);
            notifyMode = mode;
        }
        return mode;
    }

    public static void setNotifyMode(int mode) {
        notifyMode = mode;
        ApplicationLoader.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putInt(PREF_NOTIFY, mode).apply();
    }

    public static String notifyTitle() {
        return SpiderStrings.NOTIFY_TITLE;
    }

    /** The names of the modes, in their order. */
    public static CharSequence[] notifyModes() {
        return new CharSequence[]{SpiderStrings.NOTIFY_NEVER, SpiderStrings.NOTIFY_ABOUT_ME, SpiderStrings.NOTIFY_ALL};
    }

    /** Messages seen encrypted on the wire in this run (control messages included), newest last. */
    private static final Map<String, Boolean> seenEncrypted = new LinkedHashMap<String, Boolean>(256, 0.75f, false) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
            return size() > 4000;
        }
    };

    static void noteEncrypted(long dialogId, int messageId) {
        if (dialogId == 0 || messageId <= 0) {
            return;
        }
        synchronized (seenEncrypted) {
            seenEncrypted.put(dialogId + ":" + messageId, Boolean.TRUE);
        }
    }

    private static boolean arrivedEncrypted(MessageObject messageObject) {
        long dialogId = messageObject.getDialogId();
        int id = messageObject.getId();
        synchronized (seenEncrypted) {
            if (seenEncrypted.containsKey(dialogId + ":" + id)) {
                return true;
            }
        }
        return SpiderMarks.isEncrypted(dialogId, id) || isUnreadable(messageObject);
    }

    /** The key exchange, or a ciphertext this phone has no key for. */
    private static boolean isUnreadable(MessageObject messageObject) {
        String text = messageObject.messageOwner.message;
        return SpiderCodec.looksEncrypted(text) || isControlLine(text);
    }

    /** True for an encrypted message that must not ring. */
    public static boolean isSilent(MessageObject messageObject) {
        if (messageObject == null || messageObject.messageOwner == null || !arrivedEncrypted(messageObject)) {
            return false;
        }
        int mode = notifyMode();
        return mode == NOTIFY_NEVER || SpiderRelay.cameBefore(messageObject.getDialogId(), messageObject.getId()) || isUnreadable(messageObject) || mode == NOTIFY_ABOUT_ME && !messageObject.messageOwner.mentioned;
    }

    /** An encrypted message of the chat on the screen: no notification, but the usual little sound. */
    public static boolean soundsInChat(MessageObject messageObject) {
        return messageObject != null && messageObject.messageOwner != null && !isUnreadable(messageObject);
    }

    /** What a notification says instead of an encrypted message; null for other messages. */
    public static String textOf(MessageObject messageObject) {
        if (messageObject == null || messageObject.messageOwner == null || !arrivedEncrypted(messageObject)) {
            return null;
        }
        if (!messageObject.messageOwner.mentioned) {
            return SpiderStrings.NOTIFY_TEXT;
        }
        long me = UserConfig.getInstance(messageObject.currentAccount).getClientUserId();
        return SpiderMentions.names(messageObject.messageOwner, me) ? SpiderStrings.NOTIFY_TEXT_TAG : SpiderStrings.NOTIFY_TEXT_REPLY;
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
