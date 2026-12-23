/*
 * Spidergram: end-to-end encryption for chosen Telegram group chats.
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.ContactsController;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_account;

import java.util.ArrayList;
import java.util.List;

/**
 * Who may see that this person is online. With Telegram its servers apply the «last seen» setting; the
 * backup channel knows nothing of it, so this phone remembers the setting and tells the others no more
 * than Telegram would. («Is typing» is shown by Telegram whatever the setting, and here too.)
 */
final class SpiderQuiet {

    private static final String PREF = "lastSeen";
    private static final long EVERY = 6 * 3600;
    private static final int EVERYBODY = 0;
    private static final int CONTACTS = 1;
    private static final int NOBODY = 2;

    private static final long[] asked = new long[UserConfig.MAX_ACCOUNT_COUNT];
    private static final String[] loaded = new String[UserConfig.MAX_ACCOUNT_COUNT];
    private static final JSONObject[] rules = new JSONObject[UserConfig.MAX_ACCOUNT_COUNT];
    private static final List<?>[] known = new List<?>[UserConfig.MAX_ACCOUNT_COUNT];

    private SpiderQuiet() {
    }

    private static String pref(int account) {
        return PREF + UserConfig.getInstance(account).getClientUserId();
    }

    /** With Telegram here: the setting is asked for now and then. */
    static void refresh(int account) {
        long now = SpiderKeys.now();
        synchronized (asked) {
            if (now - asked[account] < EVERY && now >= asked[account]) {
                return;
            }
            asked[account] = now;
        }
        TL_account.getPrivacy req = new TL_account.getPrivacy();
        req.key = new TLRPC.TL_inputPrivacyKeyStatusTimestamp();
        ConnectionsManager.getInstance(account).sendRequest(req, (response, error) -> {
            if (response instanceof TL_account.privacyRules) {
                keep(account, ((TL_account.privacyRules) response).rules);
            } else {
                synchronized (asked) {
                    asked[account] = 0;
                }
            }
        }, ConnectionsManager.RequestFlagFailOnServerErrors);
    }

    private static void keep(int account, List<TLRPC.PrivacyRule> list) {
        try {
            int base = NOBODY;
            JSONArray yes = new JSONArray();
            JSONArray no = new JSONArray();
            for (TLRPC.PrivacyRule r : list) {
                if (r instanceof TLRPC.TL_privacyValueAllowAll) {
                    base = EVERYBODY;
                } else if (r instanceof TLRPC.TL_privacyValueAllowContacts) {
                    base = CONTACTS;
                } else if (r instanceof TLRPC.TL_privacyValueAllowUsers) {
                    add(yes, ((TLRPC.TL_privacyValueAllowUsers) r).users, 1);
                } else if (r instanceof TLRPC.TL_privacyValueDisallowUsers) {
                    add(no, ((TLRPC.TL_privacyValueDisallowUsers) r).users, 1);
                } else if (r instanceof TLRPC.TL_privacyValueAllowChatParticipants) {
                    add(yes, ((TLRPC.TL_privacyValueAllowChatParticipants) r).chats, -1);
                } else if (r instanceof TLRPC.TL_privacyValueDisallowChatParticipants) {
                    add(no, ((TLRPC.TL_privacyValueDisallowChatParticipants) r).chats, -1);
                }
            }
            String text = new JSONObject().put("b", base).put("y", yes).put("n", no).toString();
            synchronized (asked) {
                loaded[account] = null;
            }
            SpiderKeys.prefs().edit().putString(pref(account), text).apply();
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    private static void add(JSONArray to, List<Long> ids, int sign) {
        for (long id : ids) {
            to.put(sign * id);
        }
    }

    private static boolean has(JSONArray ids, long id) {
        for (int i = 0; ids != null && i < ids.length(); i++) {
            if (ids.optLong(i) == id) {
                return true;
            }
        }
        return false;
    }

    /** True if the people of this chat are not to learn from this phone that its owner is online. */
    static boolean quiet(int account, long dialogId) {
        if (SpiderGhost.hidesOnline()) {
            return true;
        }
        try {
            ArrayList<TLRPC.PrivacyRule> fresh = ContactsController.getInstance(account).getPrivacyRules(ContactsController.PRIVACY_RULES_TYPE_LASTSEEN);
            if (fresh != null && fresh != known[account]) {
                known[account] = fresh; // changed or looked at in the settings
                keep(account, fresh);
            }
            JSONObject o;
            String key = pref(account);
            synchronized (asked) {
                if (!key.equals(loaded[account])) {
                    String text = SpiderKeys.prefs().getString(key, null);
                    rules[account] = text == null ? null : new JSONObject(text);
                    loaded[account] = key;
                }
                o = rules[account];
            }
            if (o == null) {
                return false; // Telegram has never said, and shows it to everybody unless told otherwise
            }
            if (has(o.optJSONArray("n"), dialogId)) {
                return true;
            }
            if (has(o.optJSONArray("y"), dialogId)) {
                return false;
            }
            int base = o.optInt("b", EVERYBODY);
            if (base == CONTACTS && dialogId > 0) {
                TLRPC.User user = MessagesController.getInstance(account).getUser(dialogId);
                return user == null || !user.contact && !user.mutual_contact;
            }
            return base != EVERYBODY;
        } catch (Throwable e) {
            FileLog.e(e);
            return false;
        }
    }
}
