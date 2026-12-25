/*
 * Spidergram: end-to-end encryption for chosen Telegram group chats.
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.util.Base64;

import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.SerializedData;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_update;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;

/**
 * A wallpaper for both in a private chat, which Telegram sells. Telegram is told that it is for this account only. As
 * always that leaves a message with the wallpaper in the chat, and a note about this message ({@link SpiderNotes}) says
 * that it is meant for both. The phone of the other one then shows it as well. Telegram does not know of that, so it is
 * remembered here, and whoever draws a chat asks here first. Telegram's own data on the phone stay as they are.
 */
public final class SpiderWalls {

    /** What a note says: its author does not want the wallpaper of this message; or it is for both. */
    static final byte TAKEN_OFF = 0;
    static final byte FOR_BOTH = 1;

    private static final String PREFS = "spider_walls";

    /** The last word about the wallpaper of one chat. */
    private static final class Wall {
        /** When it was said. Whatever is older does not count any more. */
        final int at;
        /** The message that has brought the wallpaper. */
        final int id;
        /** Null: this account sees what Telegram has. */
        final TLRPC.WallPaper wallpaper;

        Wall(int at, int id, TLRPC.WallPaper wallpaper) {
            this.at = at;
            this.id = id;
            this.wallpaper = wallpaper;
        }
    }

    private static final Object lock = new Object();
    /** By account and chat. A chat that has been looked up and has none is here with null. */
    private static final HashMap<String, Wall> walls = new HashMap<>();
    /** Another one has just been chosen here and is on its way. */
    private static final HashSet<String> hidden = new HashSet<>();

    private SpiderWalls() {
    }

    // ---- what is shown -------------------------------------------------------------------------------------------

    /** The wallpaper that the other one of this private chat has chosen for both. Null: Telegram's word counts. */
    public static TLRPC.WallPaper of(int account, long dialogId) {
        Wall w = shown(account, dialogId);
        return w == null ? null : w.wallpaper;
    }

    /** MessageObject.isCurrentWallpaper: whether this message has brought the wallpaper that is there now. */
    public static boolean isCurrent(MessageObject message) {
        Wall w = shown(message.currentAccount, message.getDialogId());
        return w != null && w.id == message.getId();
    }

    private static Wall shown(int account, long dialogId) {
        if (dialogId <= 0 || !SpiderCircle.on(account)) {
            return null;
        }
        String key = keyOf(account, dialogId);
        synchronized (lock) {
            Wall w = hidden.contains(key) ? null : wall(key);
            return w == null || w.wallpaper == null ? null : w;
        }
    }

    // ---- storage -------------------------------------------------------------------------------------------------

    private static SharedPreferences prefs() {
        return ApplicationLoader.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static String keyOf(int account, long dialogId) {
        return SpiderKeys.uidOf(account) + "_" + dialogId;
    }

    /** Null if nothing has been said yet. Caller holds the lock. */
    private static Wall wall(String key) {
        if (walls.containsKey(key)) {
            return walls.get(key);
        }
        Wall w = null;
        try {
            String stored = prefs().getString(key, null);
            if (stored != null) {
                JSONObject j = new JSONObject(stored);
                TLRPC.WallPaper wallpaper = null;
                if (j.has("w")) {
                    SerializedData data = new SerializedData(Base64.decode(j.getString("w"), Base64.DEFAULT));
                    wallpaper = TLRPC.WallPaper.TLdeserialize(data, data.readInt32(true), true);
                }
                w = new Wall(j.getInt("at"), j.optInt("id"), wallpaper);
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
        walls.put(key, w);
        return w;
    }

    /** Caller holds the lock. */
    private static void keep(String key, Wall w) {
        walls.put(key, w);
        try {
            JSONObject j = new JSONObject().put("at", w.at);
            if (w.wallpaper != null) {
                SerializedData data = new SerializedData();
                w.wallpaper.serializeToStream(data);
                j.put("id", w.id).put("w", SpiderCircle.b64(data.toByteArray()));
            }
            prefs().edit().putString(key, j.toString()).apply();
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    static void forgetAccount(long uid) {
        synchronized (lock) {
            SharedPreferences.Editor editor = prefs().edit();
            for (String key : prefs().getAll().keySet()) {
                if (key.startsWith(uid + "_")) {
                    editor.remove(key);
                }
            }
            editor.apply();
            walls.clear();
            hidden.clear();
        }
    }

    // ---- who has the last word -----------------------------------------------------------------------------------

    /** at = when this was said; also = it also answers what was said in the same second. */
    private static void say(int account, long dialogId, Wall now, boolean also) {
        String key = keyOf(account, dialogId);
        synchronized (lock) {
            Wall before = wall(key);
            boolean shown = before != null && before.wallpaper != null;
            if (before != null && (now.at < before.at || now.at == before.at && !(also && shown))) {
                return;
            }
            hidden.remove(key);
            keep(key, now);
            if (!shown && now.wallpaper == null) {
                return; // nothing to be seen of it
            }
        }
        redraw(account, dialogId);
    }

    /** The chat looks up its wallpaper when it hears that something is new about the other one. */
    private static void redraw(final int account, final long dialogId) {
        AndroidUtilities.runOnUIThread(() -> {
            TLRPC.UserFull full = MessagesController.getInstance(account).getUserFull(dialogId);
            if (full != null) { // else the chat waits for it anyway
                NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.userInfoDidLoad, dialogId, full);
            }
        });
    }

    static boolean isWall(TLRPC.Message m) {
        return m.action instanceof TLRPC.TL_messageActionSetChatWallPaper && m.action.wallpaper != null;
    }

    /**
     * SpiderNotes: a message about the wallpaper of a private chat is about to be shown, and this is what the notes say
     * about it. True if the message itself says something else now.
     */
    static boolean onShow(int account, TLRPC.Message m, long dialogId, boolean forBoth, boolean takenOff) {
        TLRPC.TL_messageActionSetChatWallPaper a = (TLRPC.TL_messageActionSetChatWallPaper) m.action;
        boolean changed = forBoth && !a.for_both;
        if (m.out) {
            say(account, dialogId, new Wall(m.date, m.id, null), false); // this account's own choice
        } else if (takenOff) {
            say(account, dialogId, new Wall(m.date, m.id, null), true); // on another phone of this account
        } else if (forBoth) {
            say(account, dialogId, new Wall(m.date, m.id, a.wallpaper), false);
        } else if (a.for_both) {
            say(account, dialogId, new Wall(m.date, m.id, null), false); // Telegram itself has set it here
        }
        a.for_both |= forBoth;
        return changed;
    }

    /** ChatThemeController: Telegram has another wallpaper for this chat than before. */
    public static void onTelegram(int account, long dialogId) {
        if (dialogId > 0 && SpiderCircle.on(account)) {
            say(account, dialogId, new Wall((int) SpiderCircle.clock(), 0, null), true);
        }
    }

    /** SpiderCircle: this phone takes part from now on, or not any more. */
    static void onSwitched() {
        ArrayList<String> all = new ArrayList<>();
        synchronized (lock) {
            all.addAll(prefs().getAll().keySet());
        }
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            String mine = UserConfig.getInstance(a).isClientActivated() ? SpiderKeys.uidOf(a) + "_" : null;
            for (String key : all) {
                if (mine != null && key.startsWith(mine)) {
                    redraw(a, Long.parseLong(key.substring(mine.length())));
                }
            }
        }
    }

    // ---- what is done here ---------------------------------------------------------------------------------------

    /** ThemePreviewActivity: whether "for me and ..." is open to this account in this chat. */
    public static boolean canGiveBoth(int account, long dialogId) {
        return UserConfig.getInstance(account).isPremium() || dialogId > 0 && SpiderNotes.carries(account, dialogId);
    }

    /** A wallpaper has just been chosen for this chat: until Telegram has it, or the choice is called off, ours is not shown. */
    public static void hide(int account, long dialogId, boolean hide) {
        if (dialogId <= 0) {
            return;
        }
        String key = keyOf(account, dialogId);
        synchronized (lock) {
            if (hide) {
                hidden.add(key);
            } else if (!hidden.remove(key)) {
                return;
            }
        }
        if (!hide) {
            redraw(account, dialogId);
        }
    }

    /**
     * ChatThemeController.clearWallpaper: this account does not want the wallpaper of this chat any more. True if it
     * was one of ours. The other phones of this account hear of it.
     */
    public static boolean takeOff(final int account, final long dialogId) {
        final Wall w = shown(account, dialogId);
        if (w == null) {
            return false;
        }
        say(account, dialogId, new Wall((int) Math.max(SpiderCircle.clock(), w.at), w.id, null), true);
        SpiderCircle.run(() -> {
            TLRPC.TL_messageService m = new TLRPC.TL_messageService(); // the one that has brought it
            m.id = w.id;
            m.date = w.at;
            m.peer_id = new TLRPC.TL_peerUser();
            m.peer_id.user_id = dialogId;
            m.dialog_id = dialogId;
            SpiderNotes.About about = SpiderNotes.of(account, m);
            if (about != null) {
                SpiderNotes.say(SpiderKeys.uidOf(account), about, SpiderNotes.WALLPAPER, new byte[]{TAKEN_OFF});
            }
        });
        return true;
    }

    /** SpiderSold: Telegram has answered. forBoth = it was asked to do it for this account only, but it is for both. */
    static void onAnswered(int account, TLRPC.TL_messages_setChatWallPaper request, TLObject response, boolean forBoth) {
        long dialogId = Spidergram.DialogIdOf.input(request.peer);
        if (dialogId <= 0) {
            return;
        }
        if (response instanceof TLRPC.Updates) {
            long me = SpiderKeys.uidOf(account);
            for (TLRPC.Update u : ((TLRPC.Updates) response).updates) {
                TLRPC.Message m = u instanceof TL_update.TL_updateNewMessage ? ((TL_update.TL_updateNewMessage) u).message : null;
                if (m == null || !isWall(m)) {
                    continue;
                }
                SpiderNotes.About about = forBoth ? SpiderNotes.of(account, m) : null;
                boolean said = about != null && about.sender == me && SpiderNotes.say(me, about, SpiderNotes.WALLPAPER, new byte[]{FOR_BOTH});
                SpiderNotes.onShow(account, m);
                if (said) {
                    SpiderNotesUi.explainWall(account, dialogId);
                }
            }
        }
        hide(account, dialogId, false); // after an error the old one is back
    }

    private static WeakReference<BaseFragment> agreed = new WeakReference<>(null);

    /**
     * ThemePreviewActivity: a picture of one's own is about to become a wallpaper. In a chat with encryption that is a
     * surprise, for Telegram gets to see it. True if the question is on the screen; apply runs on a yes.
     */
    public static boolean ask(final BaseFragment fragment, long dialogId, final Runnable apply) {
        Activity activity = fragment.getParentActivity();
        if (dialogId == 0 || agreed.get() == fragment || activity == null || !SpiderGuard.on(fragment.getCurrentAccount(), dialogId, null)) {
            return false;
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(activity, fragment.getResourceProvider());
        builder.setTitle(SpiderStrings.WALL_PLAIN_TITLE);
        builder.setMessage(SpiderStrings.WALL_PLAIN);
        builder.setPositiveButton(SpiderStrings.WALL_PLAIN_YES, (dialog, which) -> {
            agreed = new WeakReference<>(fragment);
            apply.run();
        });
        builder.setNegativeButton(SpiderStrings.CANCEL, null);
        fragment.showDialog(builder.create());
        return true;
    }
}
