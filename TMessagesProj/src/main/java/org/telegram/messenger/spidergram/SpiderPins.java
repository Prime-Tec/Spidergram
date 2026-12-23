/*
 * Spidergram: end-to-end encryption for chosen Telegram group chats.
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram;

import android.content.Context;
import android.content.SharedPreferences;

import androidx.collection.LongSparseArray;

import org.json.JSONArray;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLRPC;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Unlimited pinned chats in "All chats" (folder 0) and Archive (folder 1).
 *
 * Telegram's servers enforce a cap on pinned dialogs (5, or 10 with Premium; 100/200 in Archive)
 * and refuse larger lists with PINNED_DIALOGS_TOO_MUCH. So the top N non-secret pinned chats go to
 * Telegram as usual (synced across devices), while everything beyond N is kept locally on this
 * phone — in preferences here and in the local dialogs table's pinned column (just as Telegram
 * already keeps pinned secret chats locally).
 *
 * When the user has no pins beyond the server cap, every lookup returns immediately with no I/O.
 */
public final class SpiderPins {

    private static final String PREF_PREFIX = "spider_pins_";
    private static final String FOLDER_KEY = "folder_";

    private static final class State {
        final long userId;
        /** folderId -> ordered local-only pinned dialog ids (top to bottom, below server pins). */
        final Map<Integer, List<Long>> order;
        /** folderId -> set of local-only pinned dialog ids for O(1) membership checks. */
        final Map<Integer, Set<Long>> sets;
        final boolean empty;

        State(long userId, Map<Integer, List<Long>> order) {
            this.userId = userId;
            Map<Integer, List<Long>> ord = new HashMap<>();
            Map<Integer, Set<Long>> setMap = new HashMap<>();
            boolean any = false;
            for (Map.Entry<Integer, List<Long>> e : order.entrySet()) {
                List<Long> list = e.getValue();
                if (list != null && !list.isEmpty()) {
                    List<Long> copy = Collections.unmodifiableList(new ArrayList<>(list));
                    ord.put(e.getKey(), copy);
                    setMap.put(e.getKey(), Collections.unmodifiableSet(new HashSet<>(copy)));
                    any = true;
                }
            }
            this.order = Collections.unmodifiableMap(ord);
            this.sets = Collections.unmodifiableMap(setMap);
            this.empty = !any;
        }
    }

    private static final State[] states = new State[UserConfig.MAX_ACCOUNT_COUNT];
    private static final Object lock = new Object();

    private SpiderPins() {
    }

    // ---- limits ----------------------------------------------------------------------------------

    /** How many non-secret pinned chats Telegram's server allows for this account in this folder. */
    public static int serverLimit(int account, int folderId) {
        MessagesController mc = MessagesController.getInstance(account);
        boolean premium = UserConfig.getInstance(account).isPremium();
        if (folderId == 0) {
            int def = mc.config.dialogFiltersPinnedLimitDefault.get() > 0 ? mc.config.dialogFiltersPinnedLimitDefault.get()
                    : (mc.config.maxPinnedDialogsCountDefault.get() > 0 ? mc.config.maxPinnedDialogsCountDefault.get() : 5);
            int prem = mc.config.dialogFiltersPinnedLimitPremium.get() > 0 ? mc.config.dialogFiltersPinnedLimitPremium.get()
                    : (mc.config.maxPinnedDialogsCountPremium.get() > 0 ? mc.config.maxPinnedDialogsCountPremium.get() : 10);
            return premium ? prem : def;
        }
        int def = mc.maxFolderPinnedDialogsCountDefault > 0 ? mc.maxFolderPinnedDialogsCountDefault : 100;
        int prem = mc.maxFolderPinnedDialogsCountPremium > 0 ? mc.maxFolderPinnedDialogsCountPremium : 200;
        return premium ? prem : def;
    }

    private static int defaultLimit(int account, int folderId) {
        MessagesController mc = MessagesController.getInstance(account);
        if (folderId == 0) {
            return mc.config.dialogFiltersPinnedLimitDefault.get() > 0 ? mc.config.dialogFiltersPinnedLimitDefault.get()
                    : (mc.config.maxPinnedDialogsCountDefault.get() > 0 ? mc.config.maxPinnedDialogsCountDefault.get() : 5);
        }
        return mc.maxFolderPinnedDialogsCountDefault > 0 ? mc.maxFolderPinnedDialogsCountDefault : 100;
    }

    // ---- state loading / saving ------------------------------------------------------------------

    private static State state(int account) {
        if (account < 0 || account >= UserConfig.MAX_ACCOUNT_COUNT || ApplicationLoader.applicationContext == null) {
            return null;
        }
        long uid = UserConfig.getInstance(account).getClientUserId();
        if (uid == 0) {
            return null;
        }
        State s = states[account];
        if (s != null && s.userId == uid) {
            return s;
        }
        synchronized (lock) {
            s = states[account];
            if (s != null && s.userId == uid) {
                return s;
            }
            Map<Integer, List<Long>> loaded = new HashMap<>();
            try {
                SharedPreferences prefs = ApplicationLoader.applicationContext.getSharedPreferences(PREF_PREFIX + uid, Context.MODE_PRIVATE);
                for (Map.Entry<String, ?> e : prefs.getAll().entrySet()) {
                    String key = e.getKey();
                    if (key == null || !key.startsWith(FOLDER_KEY) || !(e.getValue() instanceof String)) {
                        continue;
                    }
                    int folderId = Integer.parseInt(key.substring(FOLDER_KEY.length()));
                    JSONArray arr = new JSONArray((String) e.getValue());
                    ArrayList<Long> ids = new ArrayList<>(arr.length());
                    HashSet<Long> seen = new HashSet<>();
                    for (int i = 0; i < arr.length(); i++) {
                        long did = arr.optLong(i, 0);
                        if (did != 0 && seen.add(did)) {
                            ids.add(did);
                        }
                    }
                    if (!ids.isEmpty()) {
                        loaded.put(folderId, ids);
                    }
                }
            } catch (Throwable e) {
                FileLog.e(e);
            }
            s = new State(uid, loaded);
            states[account] = s;
            return s;
        }
    }

    private static void saveFolder(int account, int folderId, List<Long> ids) {
        if (account < 0 || account >= UserConfig.MAX_ACCOUNT_COUNT || ApplicationLoader.applicationContext == null) {
            return;
        }
        long uid = UserConfig.getInstance(account).getClientUserId();
        if (uid == 0) {
            return;
        }
        synchronized (lock) {
            State prev = state(account);
            Map<Integer, List<Long>> next = new HashMap<>();
            if (prev != null) {
                next.putAll(prev.order);
            }
            ArrayList<Long> clean = new ArrayList<>();
            if (ids != null) {
                HashSet<Long> seen = new HashSet<>();
                for (Long id : ids) {
                    if (id != null && id != 0 && !DialogObject.isEncryptedDialog(id) && !DialogObject.isFolderDialogId(id) && seen.add(id)) {
                        clean.add(id);
                    }
                }
            }
            if (clean.isEmpty()) {
                next.remove(folderId);
            } else {
                next.put(folderId, clean);
            }
            states[account] = new State(uid, next);
            try {
                SharedPreferences.Editor ed = ApplicationLoader.applicationContext.getSharedPreferences(PREF_PREFIX + uid, Context.MODE_PRIVATE).edit();
                if (clean.isEmpty()) {
                    ed.remove(FOLDER_KEY + folderId);
                } else {
                    JSONArray arr = new JSONArray();
                    for (long id : clean) {
                        arr.put(id);
                    }
                    ed.putString(FOLDER_KEY + folderId, arr.toString());
                }
                ed.apply();
            } catch (Throwable e) {
                FileLog.e(e);
            }
        }
    }

    // ---- queries (any thread, O(1)) --------------------------------------------------------------

    public static boolean hasAny(int account) {
        State s = state(account);
        return s != null && !s.empty;
    }

    public static boolean isLocal(int account, int folderId, long dialogId) {
        if (dialogId == 0) {
            return false;
        }
        State s = state(account);
        if (s == null || s.empty) {
            return false;
        }
        Set<Long> set = s.sets.get(folderId);
        return set != null && set.contains(dialogId);
    }

    /** Small positive pinnedNum if the DB/memory had 0, preserving relative local order below server pins. */
    public static int fallbackPinnedNum(int account, int folderId, long dialogId) {
        State s = state(account);
        if (s == null || s.empty) {
            return 1;
        }
        List<Long> list = s.order.get(folderId);
        if (list == null) {
            return 1;
        }
        int idx = list.indexOf(dialogId);
        return idx < 0 ? 1 : Math.max(1, list.size() - idx);
    }

    // ---- hooks for MessagesController & MessagesStorage -----------------------------------------

    /** MessagesController.reorderPinnedDialogs: saves the overflow tail beyond the server cap. */
    public static void setLocal(int account, int folderId, List<Long> localTail) {
        if (!hasAny(account) && (localTail == null || localTail.isEmpty())) {
            return;
        }
        saveFolder(account, folderId, localTail);
    }

    /** MessagesController.pinDialog (direct call with taskId >= 0): true if handled locally without a server request. */
    public static boolean handleDirectPin(int account, int folderId, long dialogId, boolean pin, List<TLRPC.Dialog> dialogs) {
        if (DialogObject.isEncryptedDialog(dialogId) || DialogObject.isFolderDialogId(dialogId)) {
            return false;
        }
        if (!pin) {
            return remove(account, folderId, dialogId);
        }
        int nonSecretPinned = 0;
        for (int i = 0, n = dialogs.size(); i < n; i++) {
            TLRPC.Dialog d = dialogs.get(i);
            if (d instanceof TLRPC.TL_dialogFolder) {
                continue;
            }
            if (!d.pinned) {
                break;
            }
            if (!DialogObject.isEncryptedDialog(d.id)) {
                nonSecretPinned++;
            }
        }
        if (nonSecretPinned <= serverLimit(account, folderId)) {
            return false;
        }
        synchronized (lock) {
            State s = state(account);
            ArrayList<Long> list = new ArrayList<>();
            if (s != null && s.order.get(folderId) != null) {
                list.addAll(s.order.get(folderId));
            }
            list.remove(dialogId);
            list.add(0, dialogId);
            saveFolder(account, folderId, list);
        }
        return true;
    }

    /**
     * MessagesController.reorderPinnedDialogs error callback: if the server rejected our top list
     * with PINNED_DIALOGS_TOO_MUCH (e.g. Premium expired), retry with the non-Premium cap and move
     * the trimmed chats into the local tail.
     */
    public static void onTooMuch(int account, int folderId, ArrayList<TLRPC.InputDialogPeer> sentOrder) {
        int cap = defaultLimit(account, folderId);
        if (sentOrder == null || sentOrder.size() <= cap) {
            return;
        }
        ArrayList<Long> trimmed = new ArrayList<>();
        ArrayList<TLRPC.InputDialogPeer> shorter = new ArrayList<>(cap);
        for (int i = 0; i < sentOrder.size(); i++) {
            TLRPC.InputDialogPeer peer = sentOrder.get(i);
            if (i < cap) {
                shorter.add(peer);
            } else {
                long did = inputDialogPeerId(peer);
                if (did != 0) {
                    trimmed.add(did);
                }
            }
        }
        if (!trimmed.isEmpty()) {
            synchronized (lock) {
                State s = state(account);
                ArrayList<Long> merged = new ArrayList<>(trimmed);
                if (s != null && s.order.get(folderId) != null) {
                    for (long id : s.order.get(folderId)) {
                        if (!merged.contains(id)) {
                            merged.add(id);
                        }
                    }
                }
                saveFolder(account, folderId, merged);
            }
        }
        TLRPC.TL_messages_reorderPinnedDialogs retry = new TLRPC.TL_messages_reorderPinnedDialogs();
        retry.folder_id = folderId;
        retry.force = true;
        retry.order = shorter;
        ConnectionsManager.getInstance(account).sendRequest(retry, (response, error) -> {
        });
    }

    private static long inputDialogPeerId(TLRPC.InputDialogPeer idp) {
        if (idp instanceof TLRPC.TL_inputDialogPeer) {
            TLRPC.InputPeer p = ((TLRPC.TL_inputDialogPeer) idp).peer;
            if (p instanceof TLRPC.TL_inputPeerUser) {
                return p.user_id;
            } else if (p instanceof TLRPC.TL_inputPeerChat) {
                return -p.chat_id;
            } else if (p instanceof TLRPC.TL_inputPeerChannel) {
                return -p.channel_id;
            }
        }
        return 0;
    }

    /**
     * MessagesController.loadPinnedDialogs: keeps local-only pins right below the server's pins,
     * and drops from the local list any chat the server now reports as pinned itself.
     */
    public static void appendLocal(int account, int folderId, ArrayList<TLRPC.Dialog> newPinnedDialogs, LongSparseArray<TLRPC.Dialog> dialogsDict) {
        State s = state(account);
        if (s == null || s.empty) {
            return;
        }
        List<Long> local = s.order.get(folderId);
        if (local == null || local.isEmpty()) {
            return;
        }
        HashSet<Long> already = new HashSet<>(newPinnedDialogs.size());
        for (int i = 0, n = newPinnedDialogs.size(); i < n; i++) {
            already.add(newPinnedDialogs.get(i).id);
        }
        ArrayList<Long> kept = new ArrayList<>(local.size());
        boolean changed = false;
        for (int i = 0; i < local.size(); i++) {
            long did = local.get(i);
            if (already.contains(did)) {
                changed = true; // promoted to server pin on another device
                continue;
            }
            TLRPC.Dialog d = dialogsDict.get(did);
            if (d != null && d.folder_id != folderId) {
                changed = true; // moved to/from archive
                continue;
            }
            kept.add(did);
            if (d != null) {
                newPinnedDialogs.add(d);
            }
        }
        if (changed) {
            saveFolder(account, folderId, kept);
        }
    }

    /**
     * MessagesController.processLoadedDialogs: prevents server responses (pinned=false) from wiping
     * a locally pinned dialog's pin flag and order in memory.
     */
    public static void preserve(int account, TLRPC.Dialog current, TLRPC.Dialog incoming) {
        if (incoming == null || incoming.pinned) {
            return;
        }
        if (!isLocal(account, incoming.folder_id, incoming.id)) {
            return;
        }
        incoming.pinned = true;
        incoming.pinnedNum = current != null && current.pinnedNum > 0
                ? current.pinnedNum
                : fallbackPinnedNum(account, incoming.folder_id, incoming.id);
    }

    /** Removes a dialog from a specific folder's local pins. Returns true if it was there. */
    public static boolean remove(int account, int folderId, long dialogId) {
        if (!isLocal(account, folderId, dialogId)) {
            return false;
        }
        synchronized (lock) {
            State s = state(account);
            List<Long> cur = s == null ? null : s.order.get(folderId);
            if (cur == null || !cur.contains(dialogId)) {
                return false;
            }
            ArrayList<Long> next = new ArrayList<>(cur);
            next.remove(dialogId);
            saveFolder(account, folderId, next);
            return true;
        }
    }

    /** Removes a dialog from all folders' local pins (delete, move to/from archive). */
    public static void remove(int account, long dialogId) {
        State s = state(account);
        if (s == null || s.empty || dialogId == 0) {
            return;
        }
        for (Map.Entry<Integer, Set<Long>> e : s.sets.entrySet()) {
            if (e.getValue().contains(dialogId)) {
                remove(account, e.getKey(), dialogId);
            }
        }
    }

    /** MessagesController.performLogout: clears this account's local pins. */
    public static void forget(int account, long userId) {
        synchronized (lock) {
            if (account >= 0 && account < UserConfig.MAX_ACCOUNT_COUNT) {
                states[account] = null;
            }
            if (userId != 0 && ApplicationLoader.applicationContext != null) {
                try {
                    ApplicationLoader.applicationContext.getSharedPreferences(PREF_PREFIX + userId, Context.MODE_PRIVATE)
                            .edit().clear().apply();
                } catch (Throwable e) {
                    FileLog.e(e);
                }
            }
        }
    }
}
