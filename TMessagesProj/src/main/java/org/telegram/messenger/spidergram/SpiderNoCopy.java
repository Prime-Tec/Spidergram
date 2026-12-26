/*
 * Spidergram: end-to-end encryption for chosen Telegram group chats.
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram;

import android.content.Context;
import android.content.SharedPreferences;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.R;
import org.telegram.messenger.SendMessagesHelper;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLRPC;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * «Disable Sharing» in an encrypted chat with one person: no copying, forwarding, saving and screenshots,
 * for both sides. Telegram sells the same for private chats and keeps the switch on its server. Here it goes
 * inside the encrypted messages ({@link SpiderExtras#noCopy}), and once somebody has touched it, with every
 * message of theirs: a phone that starts anew learns it from the newest ones, in whatever order they are read.
 *
 * Both apps keep to it; a changed app would not, and the sheet that turns it on says so. In groups the owner
 * has Telegram's own switch, which costs nothing.
 */
public final class SpiderNoCopy {

    /** What one of the two has chosen, and when. */
    static final class Rule {
        final boolean on;
        final int changed;

        Rule(boolean on, int changed) {
            this.on = on;
            this.changed = changed;
        }

        byte[] pack() {
            return ByteBuffer.allocate(8).putInt(on ? 1 : 0).putInt(changed).array();
        }

        /** Null unless it is well formed; newer builds may append something. */
        static Rule unpack(byte[] bytes) {
            if (bytes == null || bytes.length < 8) {
                return null;
            }
            ByteBuffer b = ByteBuffer.wrap(bytes);
            boolean on = (b.getInt() & 1) != 0;
            int changed = b.getInt();
            return changed <= 0 ? null : new Rule(on, changed);
        }
    }

    private static volatile ConcurrentHashMap<String, Rule> rules;

    private SpiderNoCopy() {
    }

    private static SharedPreferences prefs() {
        return ApplicationLoader.applicationContext.getSharedPreferences("spider_nocopy", Context.MODE_PRIVATE);
    }

    private static ConcurrentHashMap<String, Rule> rules() {
        ConcurrentHashMap<String, Rule> all = rules;
        if (all == null) {
            synchronized (SpiderNoCopy.class) {
                all = rules;
                if (all == null) {
                    all = new ConcurrentHashMap<>();
                    try {
                        for (Map.Entry<String, ?> e : prefs().getAll().entrySet()) {
                            if (e.getValue() instanceof Integer) {
                                int v = (Integer) e.getValue(); // the time, below zero = off
                                all.put(e.getKey(), new Rule(v > 0, Math.abs(v)));
                            }
                        }
                    } catch (Exception e) {
                        FileLog.e(e);
                    }
                    rules = all;
                }
            }
        }
        return all;
    }

    private static String key(long ownerUid, long dialogId, boolean mine) {
        return ownerUid + "_" + dialogId + (mine ? "_me" : "_they");
    }

    private static Rule rule(long ownerUid, long dialogId, boolean mine) {
        return dialogId <= 0 ? null : rules().get(key(ownerUid, dialogId, mine));
    }

    private static void put(long ownerUid, long dialogId, boolean mine, Rule rule) {
        String key = key(ownerUid, dialogId, mine);
        rules().put(key, rule);
        prefs().edit().putInt(key, rule.on ? rule.changed : -rule.changed).apply();
    }

    static void forgetAccount(long userId) {
        String mine = userId + "_";
        SharedPreferences.Editor editor = prefs().edit();
        for (String key : rules().keySet()) {
            if (key.startsWith(mine)) {
                rules().remove(key);
                editor.remove(key);
            }
        }
        editor.apply();
    }

    // ---- what the app asks ----------------------------------------------------------------------------

    /** Whether the switch of this chat is ours: no Premium needed, Telegram is not told. */
    public static boolean ours(int account, long dialogId) {
        return dialogId > 0 && (Spidergram.isEncrypted(account, dialogId) || SpiderAuto.waitsForKey(SpiderKeys.uidOf(account), dialogId));
    }

    /** Whether one of the two has forbidden it. Asked for every row of a chat. */
    public static boolean forbids(int account, long dialogId) {
        if (dialogId <= 0 || rules().isEmpty()) {
            return false;
        }
        return byMe(account, dialogId) || byThem(account, dialogId);
    }

    public static boolean byMe(int account, long dialogId) {
        return byMe(SpiderKeys.uidOf(account), dialogId);
    }

    public static boolean byMe(long ownerUid, long dialogId) {
        Rule rule = rule(ownerUid, dialogId, true);
        return rule != null && rule.on;
    }

    public static boolean byThem(int account, long dialogId) {
        return byThem(SpiderKeys.uidOf(account), dialogId);
    }

    public static boolean byThem(long ownerUid, long dialogId) {
        Rule rule = rule(ownerUid, dialogId, false);
        return rule != null && rule.on;
    }

    /** Restores private-chat no-copy rules from an authenticated backup without sending messages. */
    static void restoreFromBackup(long ownerUid, long dialogId, boolean me, boolean them) {
        if (ownerUid == 0 || dialogId <= 0) {
            return;
        }
        int now = (int) Math.max(1, SpiderKeys.now());
        if (me && !byMe(ownerUid, dialogId)) {
            put(ownerUid, dialogId, true, new Rule(true, now));
        }
        if (them && !byThem(ownerUid, dialogId)) {
            put(ownerUid, dialogId, false, new Rule(true, now));
        }
    }

    /** SendMessagesHelper: of the messages to be forwarded, those that may be. The buttons are gone from the chat; this is for all other ways. */
    static ArrayList<MessageObject> allowed(int account, ArrayList<MessageObject> messages) {
        if (rules().isEmpty()) {
            return messages;
        }
        ArrayList<MessageObject> out = new ArrayList<>(messages.size());
        for (MessageObject m : messages) {
            if (m == null || !forbids(account, m.getDialogId())) {
                out.add(m);
            }
        }
        if (out.size() != messages.size()) {
            Spidergram.toast(SpiderStrings.NO_COPY_FORWARD);
        }
        return out;
    }

    /** What the sheet adds to Telegram's own words, or null if the switch is Telegram's. */
    public static CharSequence note(int account, long dialogId) {
        if (!ours(account, dialogId)) {
            return null;
        }
        return SpiderCaps.everybodyHas(SpiderKeys.uidOf(account), dialogId, SpiderCaps.NO_COPY) ? SpiderStrings.NO_COPY_NOTE : SpiderStrings.NO_COPY_NOTE + " " + SpiderStrings.NO_COPY_OLD_APP;
    }

    // ---- the switch -----------------------------------------------------------------------------------

    /** MessagesController.toggleChatNoForwards: true if Telegram has nothing to do with it. */
    public static boolean toggle(int account, long dialogId, boolean on, Utilities.Callback2<Integer, TLRPC.TL_error> callback) {
        if (dialogId <= 0) {
            return false;
        }
        long ownerUid = SpiderKeys.uidOf(account);
        Rule mine = rule(ownerUid, dialogId, true);
        if (!ours(account, dialogId) && (on || !forbids(account, dialogId))) {
            return false;
        }
        TLRPC.UserFull full = MessagesController.getInstance(account).getUserFull(dialogId);
        boolean server = !on && full != null && (full.noforwards_my_enabled || full.noforwards_peer_enabled);
        if ((mine != null && mine.on) != on) {
            boolean encrypted = Spidergram.isEncrypted(account, dialogId);
            if (on && !encrypted) {
                Spidergram.toast(SpiderStrings.NO_COPY_NEEDS_KEY);
                return true;
            }
            int now = ConnectionsManager.getInstance(account).getCurrentTime();
            put(ownerUid, dialogId, true, new Rule(on, mine == null ? now : Math.max(now, mine.changed + 1)));
            refresh(account, dialogId);
            if (encrypted) {
                // The message that tells the other phone; the switch itself is attached to it like to all that follow.
                SendMessagesHelper.getInstance(account).sendMessage(SendMessagesHelper.SendMessageParams.of(
                        on ? SpiderStrings.NO_COPY_ON : SpiderStrings.NO_COPY_OFF, dialogId, null, null, null, false, null, null, null, true, 0, 0, null, false));
            } else {
                Spidergram.toast(SpiderStrings.NO_COPY_LATER);
            }
        } else if (!on && !server) {
            Spidergram.toast(SpiderStrings.NO_COPY_THEIRS);
            return true;
        }
        if (server) {
            return false; // set earlier through Telegram, it has to go there too
        }
        if (!on && byThem(account, dialogId)) {
            Spidergram.toast(SpiderStrings.NO_COPY_THEIRS);
        }
        if (callback != null) {
            AndroidUtilities.runOnUIThread(() -> callback.run(MessagesController.TOGGLE_NO_FORWARDS_RESULT_OK, null));
        }
        return true;
    }

    /** What goes along with a message of mine, null in a chat where I have never touched the switch. */
    static Rule toSend(long ownerUid, long dialogId) {
        return rule(ownerUid, dialogId, true);
    }

    /** An encrypted message of this chat has been read, mine from another device or the other person's. */
    static void onMessage(long ownerUid, long dialogId, boolean mine, Rule rule) {
        if (rule == null || dialogId <= 0 || ownerUid == 0) {
            return;
        }
        Rule old = rule(ownerUid, dialogId, mine);
        if (old != null && old.changed >= rule.changed) {
            return;
        }
        put(ownerUid, dialogId, mine, rule);
        if ((old != null && old.on) != rule.on) {
            int account = SpiderAuto.accountFor(ownerUid);
            if (account >= 0) {
                refresh(account, dialogId);
            }
        }
    }

    private static void refresh(int account, long dialogId) {
        AndroidUtilities.runOnUIThread(() -> {
            TLRPC.UserFull full = MessagesController.getInstance(account).getUserFull(dialogId);
            if (full != null) {
                NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.userInfoDidLoad, dialogId, full);
            }
            NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.updateInterfaces, MessagesController.UPDATE_MASK_CHAT);
        });
    }

    // ---- its line in the chat -------------------------------------------------------------------------

    /** The message that tells about the switch: shown as a service line, see {@link SpiderKeyLine}. */
    static boolean isNotice(String text) {
        return SpiderStrings.NO_COPY_ON.equals(text) || SpiderStrings.NO_COPY_OFF.equals(text);
    }

    static CharSequence line(int account, MessageObject message) {
        boolean on = SpiderStrings.NO_COPY_ON.equals(message.messageOwner.message);
        if (message.isOutOwner()) {
            return LocaleController.getString(on ? R.string.DisableSharingActionYou : R.string.EnableSharingActionYou);
        }
        return LocaleController.formatString(on ? R.string.DisableSharingActionOther : R.string.EnableSharingActionOther, DialogObject.getShortName(account, message.getFromChatId()));
    }
}
