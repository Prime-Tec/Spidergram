/*
 * Spidergram: end-to-end encryption for chosen Telegram group chats.
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Base64;

import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.UserObject;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_account;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * How the people who take part look: the status next to the name and the colours of the name and of the profile, which
 * Telegram sells. Telegram's own request to change them is answered on the phone, our server is told instead, and the
 * phones of the others put them on that person, as if they had come from Telegram. Who has Telegram Premium looks the
 * way Telegram says.
 *
 * They are put on in the memory of the app only. The user's flags, which say what is stored of him, stay as they were, so
 * the phone's own storage and Telegram's idea of the person are not touched.
 */
public final class SpiderLook {

    private static final String PREFS = "spider_look";

    /** A bit of the flags of a status and of a colour that Telegram does not use: this one is ours. */
    private static final int OURS = 1 << 30;

    private static final byte VERSION = 1;
    private static final byte STATUS = 1;
    private static final byte NAME = 2;
    private static final byte PROFILE = 3;

    /** Far more than there are; the first seven are places in a list. */
    private static final int MAX_COLOR = 1000;

    /** The server takes a look that was chosen a day ago at most (by its clock, hence a bit less). */
    private static final long FRESH_SECONDS = 80_000;

    private SpiderLook() {
    }

    // ---- a look --------------------------------------------------------------------------------------------------

    static final class Look {
        /** When it was chosen, by Telegram's clock. The newest one counts, whichever phone it comes from. */
        long at;
        long status;
        /** When the status goes by itself; 0 = never. */
        int until;
        /** Numbers of colours, -1 = the one everybody has. The icons stand in the background of replies and of the profile. */
        int name = -1;
        long nameIcon;
        int profile = -1;
        long profileIcon;

        Look copy() {
            Look l = new Look();
            l.at = at;
            l.status = status;
            l.until = until;
            l.name = name;
            l.nameIcon = nameIcon;
            l.profile = profile;
            l.profileIcon = profileIcon;
            return l;
        }

        /** Whenever it was chosen. */
        boolean same(Look o) {
            return o != null && status == o.status && until == o.until && name == o.name && nameIcon == o.nameIcon
                    && profile == o.profile && profileIcon == o.profileIcon;
        }

        byte[] pack() {
            ByteBuffer b = ByteBuffer.allocate(9 + 3 * 16);
            b.put(VERSION).putLong(at);
            if (status != 0) {
                b.put(STATUS).put((byte) (until == 0 ? 8 : 12)).putLong(status);
                if (until != 0) {
                    b.putInt(until);
                }
            }
            colour(b, NAME, name, nameIcon);
            colour(b, PROFILE, profile, profileIcon);
            return Arrays.copyOf(b.array(), b.position());
        }

        private static void colour(ByteBuffer b, byte what, int color, long icon) {
            if (color >= 0 || icon != 0) {
                b.put(what).put((byte) 12).putInt(color).putLong(icon);
            }
        }

        /** Null if it is not a look, or one of a later Spidergram that cannot be read here. */
        static Look parse(byte[] bytes) {
            if (bytes == null || bytes.length < 9 || bytes[0] != VERSION) {
                return null;
            }
            ByteBuffer b = ByteBuffer.wrap(bytes);
            b.get();
            Look l = new Look();
            l.at = b.getLong();
            while (b.remaining() >= 2) {
                int what = b.get();
                int length = b.get() & 0xff;
                if (length > b.remaining()) {
                    return null;
                }
                int next = b.position() + length;
                if (what == STATUS && length >= 8) {
                    l.status = b.getLong();
                    l.until = length >= 12 ? Math.max(0, b.getInt()) : 0;
                } else if ((what == NAME || what == PROFILE) && length >= 12) {
                    int color = b.getInt();
                    long icon = b.getLong();
                    if (color < 0 || color > MAX_COLOR) {
                        color = -1;
                    }
                    if (what == NAME) {
                        l.name = color;
                        l.nameIcon = icon;
                    } else {
                        l.profile = color;
                        l.profileIcon = icon;
                    }
                }
                b.position(next);
            }
            return l;
        }
    }

    // ---- what has been chosen on this phone ----------------------------------------------------------------------

    private static final class Own {
        final Look look;
        /** When this phone had joined as it told the server; another time = the server may have forgotten it since. */
        final long told;

        Own(Look look, long told) {
            this.look = look;
            this.told = told;
        }
    }

    /** Guards the own looks and changes of {@link #looks}. {@link SpiderCircle#lock} may be taken inside, not around it. */
    private static final Object lock = new Object();
    private static final HashMap<Long, Own> own = new HashMap<>();

    private static SharedPreferences prefs() {
        return ApplicationLoader.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** Null if nothing was ever chosen for this account. Caller holds the lock. */
    private static Own ownOf(long uid) {
        Own o = own.get(uid);
        if (o == null && (o = stored(uid)) != null) {
            own.put(uid, o);
        }
        return o;
    }

    private static Own stored(long uid) {
        try {
            String stored = prefs().getString("me_" + uid, null);
            JSONObject j = stored == null ? null : new JSONObject(stored);
            Look look = j == null ? null : Look.parse(Base64.decode(j.getString("d"), Base64.DEFAULT));
            return look == null ? null : new Own(look, j.optLong("t"));
        } catch (Throwable e) {
            FileLog.e(e);
            return null;
        }
    }

    /** Caller holds the lock. */
    private static void keep(long uid, Look look, long told) {
        Own before = own.get(uid);
        if (before != null && before.told == told && before.look.at == look.at && before.look.same(look)) {
            return;
        }
        own.put(uid, new Own(look, told));
        try {
            prefs().edit().putString("me_" + uid, new JSONObject().put("d", SpiderCircle.b64(look.pack())).put("t", told).toString()).apply();
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    /** True if this account may choose a status and colours: with Premium, or as one of those who take part. */
    public static boolean canChoose(int account) {
        return UserConfig.getInstance(account).isPremium() || SpiderCircle.on(account);
    }

    /** True if what is chosen for this account goes to our server and not to Telegram. */
    public static boolean isOpen(int account) {
        return !UserConfig.getInstance(account).isPremium() && SpiderCircle.on(account);
    }

    /** {@link Spidergram#localAnswer}: a change that Telegram sells. Null = let it go to Telegram. */
    static TLObject answer(int account, TLObject request) {
        final boolean isStatus = request instanceof TL_account.updateEmojiStatus;
        if (!isStatus && !(request instanceof TL_account.updateColor) || !isOpen(account)) {
            return null;
        }
        final long uid = SpiderKeys.uidOf(account);
        final long now = SpiderCircle.clock();
        synchronized (lock) {
            Own o = ownOf(uid);
            Look before = o != null ? o.look : looks == null ? null : looks.get(uid);
            Look look = before == null ? new Look() : before.copy();
            look.at = Math.max(now, look.at + 1);
            if (isStatus) {
                TLRPC.EmojiStatus s = ((TL_account.updateEmojiStatus) request).emoji_status;
                if (s instanceof TLRPC.TL_emojiStatus) {
                    look.status = ((TLRPC.TL_emojiStatus) s).document_id;
                    look.until = DialogObject.getEmojiStatusUntil(s);
                } else if (s == null || s instanceof TLRPC.TL_emojiStatusEmpty) {
                    look.status = 0;
                    look.until = 0;
                } else {
                    return null; // a gift of Telegram's
                }
            } else {
                TL_account.updateColor r = (TL_account.updateColor) request;
                if (r.color != null && !(r.color instanceof TLRPC.TL_peerColor)) {
                    return null; // the same
                }
                int color = r.color != null && (r.color.flags & 1) != 0 ? r.color.color : -1;
                long icon = r.color != null && (r.color.flags & 2) != 0 ? r.color.background_emoji_id : 0;
                if (r.for_profile) {
                    look.profile = color;
                    look.profileIcon = icon;
                } else {
                    look.name = color == uid % 7 && icon == 0 ? -1 : color; // the one Telegram gives by itself
                    look.nameIcon = icon;
                }
            }
            keep(uid, look, 0);
            if (looks != null) {
                looks.put(uid, look);
            }
        }
        show(Collections.singleton(uid));
        SpiderCircle.wake(100);
        SpidergramUi.explainLook();
        return new TLRPC.TL_boolTrue();
    }

    /** {@link SpiderCircle}, on its queue: tells the server what has been chosen here. */
    static void publish() throws Exception {
        for (SpiderCircle.Me me : SpiderCircle.joined()) {
            final Own o;
            synchronized (lock) {
                o = ownOf(me.uid);
            }
            if (o == null || o.told == me.joined) {
                continue;
            }
            final long now = SpiderCircle.clock();
            if (now - o.look.at > 3600) {
                // Not chosen just now: another phone of this person may know better, or the server may still have it.
                SpiderCircle.Card card = SpiderCircle.askAbout(me.uid);
                Look there = card == null ? null : Look.parse(card.look);
                if (there != null && there.at >= o.look.at) {
                    synchronized (lock) {
                        if (ownOf(me.uid) == o) {
                            keep(me.uid, there, me.joined);
                            if (looks != null) {
                                looks.put(me.uid, there);
                            }
                        }
                    }
                    show(Collections.singleton(me.uid));
                    continue;
                }
            }
            Look look = o.look.copy();
            look.at = Math.max(now - FRESH_SECONDS, Math.min(now + FRESH_SECONDS, look.at));
            byte[] d = look.pack();
            byte[] person = SpiderCircle.personOf(me.uid);
            JSONObject r = new JSONObject();
            r.put("op", "look");
            r.put("h", SpiderControl.toHex(person));
            r.put("dev", SpiderCircle.deviceName(me));
            r.put("d", SpiderCircle.b64(d));
            r.put("sig", SpiderCircle.b64(me.sign("spidergram/look/1", person, SpiderControl.longBytes(me.device), d)));
            int[] status = {0};
            SpiderCircle.ask(r, status);
            if (status[0] == 404) {
                SpiderCircle.onForgotten(me.uid);
                continue;
            }
            if (status[0] != 200 && status[0] != 400 && status[0] != 413) {
                throw new java.io.IOException("HTTP " + status[0]); // later
            }
            synchronized (lock) {
                if (ownOf(me.uid) == o) { // nothing else has been chosen meanwhile
                    keep(me.uid, o.look, me.joined);
                }
            }
        }
    }

    // ---- everybody -----------------------------------------------------------------------------------------------

    /** What is to be shown, by the number of the account. Null until it has been read from the phone's storage. */
    private static volatile Map<Long, Look> looks;
    private static volatile boolean asked;

    private static void load() {
        if (!asked) {
            asked = true;
            SpiderCircle.run(SpiderLook::read);
        }
    }

    /** Everything anew: at the start, and when this phone begins or stops to take part. On the queue of SpiderCircle. */
    private static void read() {
        try {
            final HashSet<Long> people = new HashSet<>();
            Map<Long, SpiderCircle.Card> cards = Collections.emptyMap();
            if (SpiderCircle.enabled()) {
                cards = SpiderCircle.known();
                people.addAll(cards.keySet());
                for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
                    people.add(SpiderKeys.uidOf(a));
                }
            }
            synchronized (lock) {
                ConcurrentHashMap<Long, Look> now = new ConcurrentHashMap<>();
                for (long uid : people) {
                    Look look = uid == 0 ? null : lookOf(uid, cards.get(uid));
                    if (look != null) {
                        now.put(uid, look);
                    }
                }
                looks = now;
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
        show(null);
    }

    /** What to show for a person: what the server says, or this phone if it knows something newer. Caller holds the lock. */
    private static Look lookOf(long uid, SpiderCircle.Card card) {
        Look there = card == null ? null : Look.parse(card.look);
        Own o = ownOf(uid);
        if (o == null) {
            return there;
        }
        long joined = SpiderCircle.joinedAt(uid);
        if (there != null && there.at >= o.look.at) {
            keep(uid, there, joined); // told by this phone, or chosen on another one of this person since
            return there;
        }
        return joined != 0 ? o.look : there; // without taking part nobody else would see it
    }

    /** {@link SpiderCircle}: the server says something new about these people. On its queue. */
    static void onCards(Collection<Long> people) {
        if (looks == null) {
            asked = true;
            read();
            return;
        }
        ArrayList<Long> changed = new ArrayList<>();
        synchronized (lock) {
            for (long uid : people) {
                Look now = lookOf(uid, SpiderCircle.cardOf(uid));
                Look before = now == null ? looks.remove(uid) : looks.put(uid, now);
                if (now == null ? before != null : !now.same(before)) {
                    changed.add(uid);
                }
            }
        }
        if (!changed.isEmpty()) {
            show(changed);
        }
    }

    /** This phone takes part from now on, or does not any more. */
    static void onSwitched() {
        asked = true;
        SpiderCircle.run(SpiderLook::read);
    }

    static void forgetAccount(long uid) {
        synchronized (lock) {
            own.remove(uid);
            prefs().edit().remove("me_" + uid).apply();
        }
        if (looks != null) {
            onSwitched(); // for the other accounts of this phone it is a person like others now
        }
    }

    // ---- on the user ---------------------------------------------------------------------------------------------

    /** MessagesController, UserConfig: a user as Telegram or the phone's storage has him. On any thread. */
    public static void onUser(int account, TLRPC.User user) {
        if (user == null) {
            return;
        }
        try {
            final Map<Long, Look> known = looks;
            if (known != null) {
                dress(user, known.get(user.id));
                return;
            }
            // The app is just starting. The own look is at hand, the others follow in a moment.
            final boolean enabled = SpiderCircle.enabled();
            load();
            if (user.id == SpiderKeys.uidOf(account)) {
                Own o = enabled ? stored(user.id) : null;
                dress(user, o == null ? null : o.look);
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    /** Puts a look on this user, or takes ours off (null). True if something is different now. */
    private static boolean dress(TLRPC.User user, Look look) {
        if (user.premium) {
            look = null; // then Telegram knows
        }
        boolean changed = false;
        if (look != null && look.status != 0) {
            if (!isOurs(user.emoji_status) || DialogObject.getEmojiStatusUntil(user.emoji_status) != look.until
                    || ((TLRPC.TL_emojiStatus) user.emoji_status).document_id != look.status) {
                TLRPC.TL_emojiStatus s = new TLRPC.TL_emojiStatus();
                s.flags = OURS | (look.until != 0 ? 1 : 0);
                s.document_id = look.status;
                s.until = look.until;
                user.emoji_status = s;
                changed = true;
            }
        } else if (isOurs(user.emoji_status)) {
            user.emoji_status = new TLRPC.TL_emojiStatusEmpty();
            changed = true;
        }
        TLRPC.PeerColor name = colour(user.color, look == null ? -1 : look.name, look == null ? 0 : look.nameIcon, (user.flags2 & 256) != 0);
        if (name != user.color) {
            user.color = name;
            changed = true;
        }
        TLRPC.PeerColor profile = colour(user.profile_color, look == null ? -1 : look.profile, look == null ? 0 : look.profileIcon, (user.flags2 & 512) != 0);
        if (profile != user.profile_color) {
            user.profile_color = profile;
            changed = true;
        }
        return changed;
    }

    /** What should stand where this colour stands: the same object if it may stay. */
    private static TLRPC.PeerColor colour(TLRPC.PeerColor now, int color, long icon, boolean stored) {
        if (color < 0 && icon == 0) {
            if (!isOurs(now) || !stored) {
                return isOurs(now) ? null : now;
            }
            // Something has to be there if the user's flags say so: he may be being written to the storage right now.
            TLRPC.TL_peerColor none = new TLRPC.TL_peerColor();
            none.color = -1;
            return none;
        }
        final int flags = OURS | (color >= 0 ? 1 : 0) | (icon != 0 ? 2 : 0);
        if (isOurs(now) && now.flags == flags && (color < 0 || now.color == color) && (icon == 0 || now.background_emoji_id == icon)) {
            return now;
        }
        TLRPC.TL_peerColor c = new TLRPC.TL_peerColor();
        c.flags = flags;
        c.color = color;
        c.background_emoji_id = icon;
        return c;
    }

    private static boolean isOurs(TLRPC.PeerColor color) {
        return color instanceof TLRPC.TL_peerColor && (color.flags & OURS) != 0;
    }

    /** True if this status has come from Spidergram, not from Telegram. */
    public static boolean isOurs(TLRPC.EmojiStatus status) {
        return status instanceof TLRPC.TL_emojiStatus && (((TLRPC.TL_emojiStatus) status).flags & OURS) != 0;
    }

    /** True if such a status stands next to this name now. Telegram shows one only for those with Premium. */
    public static boolean hasStatus(TLRPC.User user) {
        return user != null && isOurs(user.emoji_status) && UserObject.getEmojiStatusDocumentId(user) != null;
    }

    /** Puts what is known now on the users the app has in its memory: on these people, or on everybody (null). */
    private static void show(final Collection<Long> people) {
        AndroidUtilities.runOnUIThread(() -> {
            for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
                try {
                    if (UserConfig.getInstance(a).isClientActivated()) {
                        show(a, people);
                    }
                } catch (Throwable e) {
                    FileLog.e(e);
                }
            }
        });
    }

    private static void show(int account, Collection<Long> people) {
        final Map<Long, Look> known = looks;
        if (known == null) {
            return; // read() comes back to it
        }
        final MessagesController controller = MessagesController.getInstance(account);
        final TLRPC.User self = UserConfig.getInstance(account).getCurrentUser();
        final ArrayList<TLRPC.User> changed = new ArrayList<>();
        // The own user may be another object there than among the others.
        boolean selfChanged = self != null && (people == null || people.contains(self.id)) && dress(self, known.get(self.id));
        if (selfChanged) {
            changed.add(self);
        }
        if (people == null) {
            for (TLRPC.User user : controller.getUsers().values()) {
                if (dress(user, known.get(user.id))) {
                    changed.add(user);
                }
            }
        } else {
            for (long uid : people) {
                TLRPC.User user = controller.getUser(uid);
                if (user != null && dress(user, known.get(uid))) {
                    changed.add(user);
                }
            }
        }
        if (changed.isEmpty()) {
            return;
        }
        for (TLRPC.User user : changed) {
            controller.updateEmojiStatusUntilUpdate(user.id, user.emoji_status);
        }
        if (selfChanged) {
            NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.userEmojiStatusUpdated, self);
        }
        NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.updateInterfaces,
                MessagesController.UPDATE_MASK_EMOJI_STATUS | MessagesController.UPDATE_MASK_NAME);
    }
}
