/*
 * Spidergram: A5 security toggles & "Max Protection" settings store (global + per-chat overrides).
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONObject;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;

/**
 * Stores all A5 security switches per Telegram account ({@code ownerUid}), both global defaults
 * and per-chat tri-state overrides ({@link #OVERRIDE_INHERIT}, {@link #OVERRIDE_ON}, {@link #OVERRIDE_OFF}).
 *
 * <p>All strict toggles default to OFF so updating the app does not surprise users. One deliberate
 * default change approved by the owner: notifications in encrypted chats default to
 * {@link #NOTIFY_NAME_AND_TEXT}.
 *
 * <p>"Max Protection" sits above the individual toggles (globally or per-chat). While active, the
 * effective values of all 5 protections are forced ON (and notifications to {@link #NOTIFY_NOTHING}),
 * while the user's underlying individual preferences remain intact and immediately return if Max
 * Protection is turned off.
 */
public final class SpiderSecurityPrefs {

    public static final int OVERRIDE_INHERIT = 0;
    public static final int OVERRIDE_ON = 1;
    public static final int OVERRIDE_OFF = 2;

    /** Notifications in encrypted chats: inherit global (per-chat only). */
    public static final int NOTIFY_INHERIT = 0;
    /** Default: show sender name and decrypted message text (unless app passcode lock is active). */
    public static final int NOTIFY_NAME_AND_TEXT = 1;
    /** Show sender/chat name and "🔒 Шифрованное сообщение". */
    public static final int NOTIFY_NAME_ONLY = 2;
    /** Show only "Новое сообщение" with no name, chat title, avatar, or preview (watches too). */
    public static final int NOTIFY_NOTHING = 3;

    private static final String PREFS = "spidergram_security_prefs";

    public static final class GlobalConfig {
        public boolean maxProtection;
        public boolean alwaysEncrypt;
        public boolean noScreenshots;
        public boolean noKeyboardLearning;
        public int notifyMode = NOTIFY_NAME_AND_TEXT;
        public boolean confirmNewDevices;
    }

    public static final class ChatOverride {
        public int maxProtection = OVERRIDE_INHERIT;
        public int alwaysEncrypt = OVERRIDE_INHERIT;
        public int noScreenshots = OVERRIDE_INHERIT;
        public int noKeyboardLearning = OVERRIDE_INHERIT;
        public int notifyMode = NOTIFY_INHERIT;
        public int confirmNewDevices = OVERRIDE_INHERIT;
        /** In-band peer signal (TAG_CONFIRM_DEVICES) in DMs: whether peer requires confirmation. */
        public boolean peerConfirmOn;
        public int peerConfirmChanged;
        /** Local timestamp of our own confirmNewDevices rule for in-band signaling. */
        public int myConfirmChanged;
    }

    public static final class Effective {
        public boolean maxProtection;
        public boolean alwaysEncrypt;
        public boolean noScreenshots;
        public boolean noKeyboardLearning;
        public int notifyMode;
        public boolean confirmNewDevices;
        public boolean peerConfirmNewDevices;
    }

    private static final Object LOCK = new Object();
    private static final Map<Long, GlobalConfig> globals = new HashMap<>();
    private static final Map<String, ChatOverride> overrides = new HashMap<>();
    private static boolean loaded;

    private SpiderSecurityPrefs() {
    }

    private static SharedPreferences prefs() {
        return ApplicationLoader.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static void ensureLoadedLocked() {
        if (loaded || ApplicationLoader.applicationContext == null) {
            return;
        }
        loaded = true;
        try {
            String raw = prefs().getString("v1", null);
            if (raw == null) {
                return;
            }
            JSONObject root = new JSONObject(raw);
            JSONObject gObj = root.optJSONObject("g");
            if (gObj != null) {
                for (Iterator<String> it = gObj.keys(); it.hasNext(); ) {
                    String k = it.next();
                    JSONObject o = gObj.getJSONObject(k);
                    GlobalConfig gc = new GlobalConfig();
                    gc.maxProtection = o.optBoolean("max", false);
                    gc.alwaysEncrypt = o.optBoolean("ae", false);
                    gc.noScreenshots = o.optBoolean("ns", false);
                    gc.noKeyboardLearning = o.optBoolean("kb", false);
                    gc.notifyMode = o.optInt("nt", NOTIFY_NAME_AND_TEXT);
                    gc.confirmNewDevices = o.optBoolean("cd", false);
                    globals.put(Long.parseLong(k), gc);
                }
            }
            JSONObject cObj = root.optJSONObject("c");
            if (cObj != null) {
                for (Iterator<String> it = cObj.keys(); it.hasNext(); ) {
                    String k = it.next();
                    JSONObject o = cObj.getJSONObject(k);
                    ChatOverride co = new ChatOverride();
                    co.maxProtection = o.optInt("max", OVERRIDE_INHERIT);
                    co.alwaysEncrypt = o.optInt("ae", OVERRIDE_INHERIT);
                    co.noScreenshots = o.optInt("ns", OVERRIDE_INHERIT);
                    co.noKeyboardLearning = o.optInt("kb", OVERRIDE_INHERIT);
                    co.notifyMode = o.optInt("nt", NOTIFY_INHERIT);
                    co.confirmNewDevices = o.optInt("cd", OVERRIDE_INHERIT);
                    co.peerConfirmOn = o.optBoolean("pcd", false);
                    co.peerConfirmChanged = o.optInt("pcdt", 0);
                    co.myConfirmChanged = o.optInt("mcdt", 0);
                    overrides.put(k, co);
                }
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    private static void saveLocked() {
        if (ApplicationLoader.applicationContext == null) {
            return;
        }
        try {
            JSONObject root = new JSONObject();
            JSONObject gObj = new JSONObject();
            for (Map.Entry<Long, GlobalConfig> e : globals.entrySet()) {
                GlobalConfig gc = e.getValue();
                JSONObject o = new JSONObject();
                o.put("max", gc.maxProtection);
                o.put("ae", gc.alwaysEncrypt);
                o.put("ns", gc.noScreenshots);
                o.put("kb", gc.noKeyboardLearning);
                o.put("nt", gc.notifyMode);
                o.put("cd", gc.confirmNewDevices);
                gObj.put(Long.toString(e.getKey()), o);
            }
            JSONObject cObj = new JSONObject();
            for (Map.Entry<String, ChatOverride> e : overrides.entrySet()) {
                ChatOverride co = e.getValue();
                JSONObject o = new JSONObject();
                o.put("max", co.maxProtection);
                o.put("ae", co.alwaysEncrypt);
                o.put("ns", co.noScreenshots);
                o.put("kb", co.noKeyboardLearning);
                o.put("nt", co.notifyMode);
                o.put("cd", co.confirmNewDevices);
                o.put("pcd", co.peerConfirmOn);
                o.put("pcdt", co.peerConfirmChanged);
                o.put("mcdt", co.myConfirmChanged);
                cObj.put(e.getKey(), o);
            }
            root.put("g", gObj);
            root.put("c", cObj);
            prefs().edit().putString("v1", root.toString()).commit();
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    private static String ck(long ownerUid, long dialogId) {
        return ownerUid + ":" + dialogId;
    }

    public static GlobalConfig getGlobal(long ownerUid) {
        synchronized (LOCK) {
            ensureLoadedLocked();
            GlobalConfig gc = globals.get(ownerUid);
            if (gc == null) {
                return new GlobalConfig();
            }
            GlobalConfig copy = new GlobalConfig();
            copy.maxProtection = gc.maxProtection;
            copy.alwaysEncrypt = gc.alwaysEncrypt;
            copy.noScreenshots = gc.noScreenshots;
            copy.noKeyboardLearning = gc.noKeyboardLearning;
            copy.notifyMode = gc.notifyMode;
            copy.confirmNewDevices = gc.confirmNewDevices;
            return copy;
        }
    }

    public static void setGlobal(long ownerUid, GlobalConfig next) {
        if (ownerUid == 0 || next == null) {
            return;
        }
        synchronized (LOCK) {
            ensureLoadedLocked();
            GlobalConfig copy = new GlobalConfig();
            copy.maxProtection = next.maxProtection;
            copy.alwaysEncrypt = next.alwaysEncrypt;
            copy.noScreenshots = next.noScreenshots;
            copy.noKeyboardLearning = next.noKeyboardLearning;
            copy.notifyMode = next.notifyMode;
            copy.confirmNewDevices = next.confirmNewDevices;
            globals.put(ownerUid, copy);
            saveLocked();
        }
    }

    public static ChatOverride getChatOverride(long ownerUid, long dialogId) {
        synchronized (LOCK) {
            ensureLoadedLocked();
            ChatOverride co = overrides.get(ck(ownerUid, dialogId));
            if (co == null) {
                return new ChatOverride();
            }
            ChatOverride copy = new ChatOverride();
            copy.maxProtection = co.maxProtection;
            copy.alwaysEncrypt = co.alwaysEncrypt;
            copy.noScreenshots = co.noScreenshots;
            copy.noKeyboardLearning = co.noKeyboardLearning;
            copy.notifyMode = co.notifyMode;
            copy.confirmNewDevices = co.confirmNewDevices;
            copy.peerConfirmOn = co.peerConfirmOn;
            copy.peerConfirmChanged = co.peerConfirmChanged;
            copy.myConfirmChanged = co.myConfirmChanged;
            return copy;
        }
    }

    public static void setChatOverride(long ownerUid, long dialogId, ChatOverride next) {
        if (ownerUid == 0 || dialogId == 0 || next == null) {
            return;
        }
        synchronized (LOCK) {
            ensureLoadedLocked();
            ChatOverride copy = new ChatOverride();
            copy.maxProtection = next.maxProtection;
            copy.alwaysEncrypt = next.alwaysEncrypt;
            copy.noScreenshots = next.noScreenshots;
            copy.noKeyboardLearning = next.noKeyboardLearning;
            copy.notifyMode = next.notifyMode;
            copy.confirmNewDevices = next.confirmNewDevices;
            copy.peerConfirmOn = next.peerConfirmOn;
            copy.peerConfirmChanged = next.peerConfirmChanged;
            copy.myConfirmChanged = next.myConfirmChanged;
            overrides.put(ck(ownerUid, dialogId), copy);
            saveLocked();
        }
    }

    /** Returns all dialogIds that have explicit per-chat A5 overrides for this account (for A4 backup). */
    public static Set<Long> listOverriddenDialogs(long ownerUid) {
        Set<Long> out = new HashSet<>();
        if (ownerUid == 0) {
            return out;
        }
        String prefix = ownerUid + ":";
        synchronized (LOCK) {
            ensureLoadedLocked();
            for (String k : overrides.keySet()) {
                if (k.startsWith(prefix)) {
                    try {
                        long did = Long.parseLong(k.substring(prefix.length()));
                        if (did != 0) {
                            out.add(did);
                        }
                    } catch (NumberFormatException ignore) {
                    }
                }
            }
        }
        return out;
    }

    private static boolean resolveBool(boolean globalVal, int overrideVal) {
        if (overrideVal == OVERRIDE_ON) {
            return true;
        }
        if (overrideVal == OVERRIDE_OFF) {
            return false;
        }
        return globalVal;
    }

    public static Effective effective(long ownerUid, long dialogId) {
        synchronized (LOCK) {
            ensureLoadedLocked();
            GlobalConfig gc = globals.get(ownerUid);
            if (gc == null) {
                gc = new GlobalConfig();
            }
            ChatOverride co = dialogId != 0 ? overrides.get(ck(ownerUid, dialogId)) : null;
            if (co == null) {
                co = new ChatOverride();
            }
            Effective eff = new Effective();
            eff.maxProtection = resolveBool(gc.maxProtection, co.maxProtection);
            eff.peerConfirmNewDevices = co.peerConfirmOn;
            if (eff.maxProtection) {
                eff.alwaysEncrypt = true;
                eff.noScreenshots = true;
                eff.noKeyboardLearning = true;
                eff.notifyMode = NOTIFY_NOTHING;
                eff.confirmNewDevices = true;
            } else {
                eff.alwaysEncrypt = resolveBool(gc.alwaysEncrypt, co.alwaysEncrypt);
                eff.noScreenshots = resolveBool(gc.noScreenshots, co.noScreenshots);
                eff.noKeyboardLearning = resolveBool(gc.noKeyboardLearning, co.noKeyboardLearning);
                eff.notifyMode = co.notifyMode != NOTIFY_INHERIT ? co.notifyMode : gc.notifyMode;
                eff.confirmNewDevices = resolveBool(gc.confirmNewDevices, co.confirmNewDevices);
            }
            return eff;
        }
    }

    public static boolean isAlwaysEncrypt(int account, long dialogId) {
        long uid = SpiderKeys.uidOf(account);
        return uid != 0 && dialogId != 0 && effective(uid, dialogId).alwaysEncrypt;
    }

    public static boolean isNoScreenshots(int account, long dialogId) {
        long uid = SpiderKeys.uidOf(account);
        return uid != 0 && dialogId != 0 && (effective(uid, dialogId).noScreenshots || SpiderNoCopy.forbids(account, dialogId));
    }

    public static boolean isNoKeyboardLearning(int account, long dialogId) {
        long uid = SpiderKeys.uidOf(account);
        return uid != 0 && dialogId != 0 && effective(uid, dialogId).noKeyboardLearning;
    }

    public static int notifyMode(int account, long dialogId) {
        long uid = SpiderKeys.uidOf(account);
        return uid == 0 ? NOTIFY_NAME_AND_TEXT : effective(uid, dialogId).notifyMode;
    }

    public static boolean myConfirmNewDevices(long ownerUid, long dialogId) {
        return ownerUid != 0 && dialogId > 0 && effective(ownerUid, dialogId).confirmNewDevices;
    }

    public static boolean effectiveConfirmNewDevices(long ownerUid, long dialogId) {
        if (ownerUid == 0 || dialogId <= 0) {
            return false;
        }
        Effective e = effective(ownerUid, dialogId);
        return e.confirmNewDevices || e.peerConfirmNewDevices;
    }

    /** Returns the rule to embed inside outgoing DM encrypted messages (TAG_CONFIRM_DEVICES). */
    static SpiderNoCopy.Rule outgoingConfirmRule(long ownerUid, long dialogId) {
        if (ownerUid == 0 || dialogId <= 0) {
            return null;
        }
        boolean on = myConfirmNewDevices(ownerUid, dialogId);
        synchronized (LOCK) {
            ensureLoadedLocked();
            String key = ck(ownerUid, dialogId);
            ChatOverride co = overrides.get(key);
            int ts = co == null ? 0 : co.myConfirmChanged;
            if (!on && ts == 0) {
                return null; // never touched: zero overhead for ordinary users
            }
            if (ts <= 0) {
                ts = (int) Math.max(1, SpiderKeys.now());
                if (co == null) {
                    co = new ChatOverride();
                    overrides.put(key, co);
                }
                co.myConfirmChanged = ts;
                saveLocked();
            }
            return new SpiderNoCopy.Rule(on, ts);
        }
    }

    /** Marks a timestamp when user toggles confirmNewDevices or maxProtection so the peer gets updated. */
    public static void touchMyConfirmTimestamp(long ownerUid, long dialogId) {
        if (ownerUid == 0) {
            return;
        }
        int now = (int) Math.max(1, SpiderKeys.now());
        synchronized (LOCK) {
            ensureLoadedLocked();
            if (dialogId > 0) {
                String key = ck(ownerUid, dialogId);
                ChatOverride co = overrides.get(key);
                if (co == null) {
                    co = new ChatOverride();
                    overrides.put(key, co);
                }
                co.myConfirmChanged = Math.max(now, co.myConfirmChanged + 1);
            } else {
                String prefix = ownerUid + ":";
                for (Map.Entry<String, ChatOverride> e : overrides.entrySet()) {
                    if (e.getKey().startsWith(prefix)) {
                        e.getValue().myConfirmChanged = Math.max(now, e.getValue().myConfirmChanged + 1);
                    }
                }
            }
            saveLocked();
        }
    }

    /** Records an incoming TAG_CONFIRM_DEVICES rule from a private-chat peer inside the encrypted message. */
    static boolean onIncomingConfirmRule(long ownerUid, long dialogId, boolean mine, SpiderNoCopy.Rule rule) {
        if (ownerUid == 0 || dialogId <= 0 || rule == null || mine) {
            return false;
        }
        synchronized (LOCK) {
            ensureLoadedLocked();
            String key = ck(ownerUid, dialogId);
            ChatOverride co = overrides.get(key);
            if (co == null) {
                co = new ChatOverride();
                overrides.put(key, co);
            }
            if (rule.changed > co.peerConfirmChanged) {
                boolean prev = co.peerConfirmOn;
                co.peerConfirmOn = rule.on;
                co.peerConfirmChanged = rule.changed;
                saveLocked();
                return prev != rule.on;
            }
            return false;
        }
    }

    static void forgetAccount(long ownerUid) {
        if (ownerUid == 0) {
            return;
        }
        synchronized (LOCK) {
            ensureLoadedLocked();
            globals.remove(ownerUid);
            String prefix = ownerUid + ":";
            overrides.entrySet().removeIf(e -> e.getKey().startsWith(prefix));
            saveLocked();
        }
    }
}
