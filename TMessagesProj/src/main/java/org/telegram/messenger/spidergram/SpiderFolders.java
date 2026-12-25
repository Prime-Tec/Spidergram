package org.telegram.messenger.spidergram;

import android.content.SharedPreferences;
import android.util.Base64;

import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.SerializedData;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.Vector;
import org.telegram.tgnet.tl.TL_chatlists;

import java.util.ArrayList;
import java.util.TreeMap;

/**
 * More folders than Telegram allows. Those that no longer fit get numbers Telegram never gives, and it is not told of
 * them: what the app wants to store on the server is kept here, and is added to what the server says about folders.
 * The rest of the app treats them like any other.
 */
public final class SpiderFolders {

    /** Telegram's own numbers end at 255. */
    static final int FIRST = 1000;
    /** All folders together: every one of them is counted anew with every message. */
    private static final int LIMIT = 50;

    private static final Object lock = new Object();

    private SpiderFolders() {
    }

    public static boolean isOurs(int id) {
        return id >= FIRST;
    }

    private static boolean isOpen(int account) {
        return SpiderPremium.unlocked(account);
    }

    /** How many folders there can be, "All chats" among them. */
    public static int limit(int account) {
        return isOpen(account) ? LIMIT : MessagesController.getInstance(account).config.dialogFiltersLimitPremium.get();
    }

    /** The number for a new folder: Telegram's (free) one as long as there is room on the server. */
    public static int idFor(int account, int free) {
        if (!isOpen(account)) {
            return free;
        }
        MessagesController controller = MessagesController.getInstance(account);
        int there = 0;
        int ours = FIRST;
        for (MessagesController.DialogFilter filter : controller.getDialogFilters()) {
            if (isOurs(filter.id)) {
                ours = Math.max(ours, filter.id + 1);
            } else if (!filter.isDefault()) {
                there++;
            }
        }
        int room = UserConfig.getInstance(account).isPremium() ? controller.config.dialogFiltersLimitPremium.get() : controller.config.dialogFiltersLimitDefault.get();
        return there < room ? free : ours;
    }

    // What is stored: every folder as the app would have sent it to the server

    private static SharedPreferences prefs(long uid) {
        return ApplicationLoader.applicationContext.getSharedPreferences("spider_folders_" + uid, 0);
    }

    private static ArrayList<TLRPC.DialogFilter> stored(long uid) {
        TreeMap<Integer, TLRPC.DialogFilter> filters = new TreeMap<>();
        for (Object value : prefs(uid).getAll().values()) {
            try {
                SerializedData data = new SerializedData(Base64.decode((String) value, Base64.NO_WRAP));
                TLRPC.DialogFilter filter = TLRPC.DialogFilter.TLdeserialize(data, data.readInt32(true), true);
                filters.put(filter.id, filter);
            } catch (Throwable e) {
                FileLog.e(e);
            }
        }
        return new ArrayList<>(filters.values());
    }

    static void forgetAccount(long uid) {
        prefs(uid).edit().clear().apply();
    }

    /** Answers what the server cannot do with our folders, or null. */
    static TLObject answer(int account, TLObject request) {
        if (request instanceof TLRPC.TL_messages_updateDialogFilter) {
            TLRPC.TL_messages_updateDialogFilter r = (TLRPC.TL_messages_updateDialogFilter) request;
            long uid = SpiderKeys.uidOf(account);
            if (!isOurs(r.id) || uid == 0) {
                return null;
            }
            synchronized (lock) {
                if (r.filter == null) {
                    prefs(uid).edit().remove("" + r.id).apply();
                } else {
                    SerializedData data = new SerializedData();
                    r.filter.serializeToStream(data);
                    prefs(uid).edit().putString("" + r.id, Base64.encodeToString(data.toByteArray(), Base64.NO_WRAP)).apply();
                    data.cleanup();
                }
            }
            return new TLRPC.TL_boolTrue();
        }
        if (request instanceof TLRPC.TL_messages_updateDialogFiltersOrder) {
            ArrayList<Integer> order = ((TLRPC.TL_messages_updateDialogFiltersOrder) request).order;
            for (int i = order.size() - 1; i >= 0; i--) {
                if (isOurs(order.get(i))) {
                    order.remove(i);
                }
            }
            return null;
        }
        if (request instanceof TL_chatlists.TL_chatlists_getExportedInvites && isOurs(((TL_chatlists.TL_chatlists_getExportedInvites) request).chatlist.filter_id)) {
            return new TL_chatlists.TL_chatlists_exportedInvites();
        }
        return null;
    }

    /** A link to a folder can only be given out by Telegram. */
    static void check(TLObject request) throws Spidergram.Blocked {
        if (request instanceof TL_chatlists.TL_chatlists_exportChatlistInvite && isOurs(((TL_chatlists.TL_chatlists_exportChatlistInvite) request).chatlist.filter_id)) {
            throw new Spidergram.Blocked("folder");
        }
    }

    /** Telegram's folders with ours behind them. */
    static TLObject onAnswered(int account, TLObject response) {
        long uid = SpiderKeys.uidOf(account);
        if (uid != 0 && isOpen(account)) {
            synchronized (lock) {
                if (response instanceof TLRPC.TL_messages_dialogFilters) {
                    ((TLRPC.TL_messages_dialogFilters) response).filters.addAll(stored(uid));
                } else if (response instanceof Vector) {
                    ((Vector) response).objects.addAll(stored(uid));
                }
            }
        }
        return response;
    }

    /** Where our folders stand among the others; null if there are none. */
    static String order(ArrayList<Integer> order) {
        StringBuilder all = new StringBuilder();
        boolean ours = false;
        for (int id : order) {
            all.append(all.length() == 0 ? "" : ",").append(id);
            ours |= isOurs(id);
        }
        return ours ? all.toString() : null;
    }

    /** Puts our folders back to their places: each one behind the one it stood behind. */
    static void restore(String remembered, ArrayList<Integer> order) {
        if (remembered == null) {
            return;
        }
        int before = -1;
        for (String part : remembered.split(",")) {
            Integer id = Integer.parseInt(part);
            int at = order.indexOf(id);
            if (at < 0) {
                continue;
            }
            if (isOurs(id)) {
                order.remove(at);
                order.add(at = at <= before ? before : before + 1, id);
            }
            before = at;
        }
    }
}
