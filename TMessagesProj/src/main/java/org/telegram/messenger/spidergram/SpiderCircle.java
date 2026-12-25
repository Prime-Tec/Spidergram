/*
 * Spidergram: end-to-end encryption for chosen Telegram group chats.
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram;

import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.DispatchQueue;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLRPC;

import java.io.File;
import java.net.URLDecoder;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

/**
 * The people who use Spidergram, outside encrypted chats too.
 *
 * What Telegram takes only from those who pay (premium reactions, animated emoji in a text, message effects, a status, the
 * colours of a name) is passed on between Spidergram phones by our own server, and Telegram gets nothing of it. For that
 * a phone has to show whose account it is, or anybody could react in somebody else's name. It asks Telegram for the
 * signed data every Mini App gets about its user; the keys of this phone are named in it. The server checks Telegram's
 * signature and writes these keys next to the account ("joining"). It keeps a hash of the account's number, not more.
 *
 * {@link SpiderNotes} are about messages, {@link SpiderLook} is about people. This class keeps the keys of this phone and
 * the cards of the others, and asks the server for news while the app is on the screen.
 */
public final class SpiderCircle {

    private static final String PREFS = "spider_circle";
    private static final String FILE = "spidergram_circle.db";

    private static final int BUCKETS = 2048;
    private static final int MAX_ASK = 100;
    private static final int DEVICE_BYTES = 8 + 4 + 32 + 32;

    private static final long POLL_MS = 60_000;
    private static final long OPEN_POLL_MS = 20_000;
    private static final long MIN_GAP_MS = 1_500;
    private static final long REST_MS = 6 * 3600_000L;
    private static final long JOIN_TIMEOUT_MS = 60_000;
    private static final long JOIN_AGAIN = 30L * 24 * 3600;
    /** The server forgets a device after 100 days. */
    private static final long JOIN_LASTS = 95L * 24 * 3600;

    private static final DispatchQueue queue = new DispatchQueue("spiderCircle");
    private static final Runnable tick = SpiderCircle::tick;

    /** Guards everything below, and the database, also for {@link SpiderNotes}. */
    static final Object lock = new Object();

    // ---- this phone ----------------------------------------------------------------------------------------------

    /** The keys of one account on this phone. They have nothing to do with those of the encrypted chats. */
    static final class Me {
        final long uid;
        long device;
        byte[] signing;
        byte[] signingPublic;
        byte[] opening;
        byte[] openingPublic;
        /** By the server's clock; 0 = not taking part (yet). */
        long joined;
        long triedMs;
        int failures;

        Me(long uid) {
            this.uid = uid;
        }

        byte[] sign(String what, byte[]... parts) {
            return SpiderPq.ed25519Sign(signing, SpiderControl.concat(what.getBytes(StandardCharsets.US_ASCII), SpiderControl.concat(parts)));
        }
    }

    private static final HashMap<Long, Me> mine = new HashMap<>();
    private static volatile Boolean enabled;

    private SpiderCircle() {
    }

    private static SharedPreferences prefs() {
        return ApplicationLoader.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** The switch in the settings. */
    public static boolean enabled() {
        final Boolean known = enabled;
        if (known != null) {
            return known;
        }
        synchronized (lock) {
            if (enabled == null) {
                if (ApplicationLoader.applicationContext == null) {
                    return false;
                }
                enabled = !prefs().getBoolean("off", false);
            }
            return enabled;
        }
    }

    /** Whether the person has been told who sees what Telegram does not get. */
    static boolean isExplained() {
        return prefs().getBoolean("explained", false);
    }

    static void setExplained() {
        prefs().edit().putBoolean("explained", true).apply();
    }

    /** The same about a status and colours. */
    static boolean isLookExplained() {
        return prefs().getBoolean("explained_look", false);
    }

    static void setLookExplained() {
        prefs().edit().putBoolean("explained_look", true).apply();
    }

    /** True if this account takes part: what Telegram asks money for is then open to it, for those who have Spidergram. */
    public static boolean on(int account) {
        return on(SpiderKeys.uidOf(account));
    }

    static boolean on(long uid) {
        try {
            if (uid == 0 || !enabled()) {
                return false;
            }
            synchronized (lock) {
                return isIn(me(uid));
            }
        } catch (Throwable e) {
            FileLog.e(e);
            return false;
        }
    }

    /** When this phone joined for this account, by the server's clock; 0 = it does not take part. */
    static long joinedAt(long uid) {
        synchronized (lock) {
            return uid == 0 ? 0 : me(uid).joined;
        }
    }

    private static boolean isIn(Me me) {
        return me != null && me.joined != 0 && clock() - me.joined < JOIN_LASTS;
    }

    /** Telegram's clock: the same on all phones, whatever their own ones say. */
    static long clock() {
        return ConnectionsManager.getInstance(UserConfig.selectedAccount).getCurrentTime();
    }

    /** Caller holds the lock. The private keys are not opened here, see {@link #keysOf}. */
    private static Me me(long uid) {
        Me me = mine.get(uid);
        if (me == null) {
            me = new Me(uid);
            try {
                String stored = prefs().getString("me_" + uid, null);
                if (stored != null) {
                    JSONObject o = new JSONObject(stored);
                    me.device = o.optLong("dev");
                    me.joined = o.optLong("at");
                }
            } catch (Throwable e) {
                FileLog.e(e);
            }
            mine.put(uid, me);
        }
        return me;
    }

    /** This account with its keys, or null if the phone's key store does not give them right now. Not on the UI thread. */
    static Me keysOf(long uid, boolean create) {
        synchronized (lock) {
            Me me = me(uid);
            if (me.signing != null) {
                return me;
            }
            byte[] keys = null;
            try {
                String stored = prefs().getString("me_" + uid, null);
                if (stored != null) {
                    boolean[] lost = new boolean[1];
                    keys = SpiderKeys.unwrap(new JSONObject(stored).optString("w"), lost);
                    if (keys == null && !lost[0]) {
                        return null;
                    }
                }
            } catch (Throwable e) {
                FileLog.e(e);
            }
            if (keys == null || keys.length != 64) {
                if (!create) {
                    return null;
                }
                keys = SpiderControl.concat(SpiderPq.ed25519Generate().privateKey, SpiderPq.x25519Generate().privateKey);
                me.device = ByteBuffer.wrap(SpiderCrypto.randomBytes(8)).getLong();
                me.joined = 0;
            }
            me.signing = Arrays.copyOfRange(keys, 0, 32);
            me.opening = Arrays.copyOfRange(keys, 32, 64);
            me.signingPublic = SpiderPq.ed25519Public(me.signing);
            me.openingPublic = SpiderPq.x25519Public(me.opening);
            save(me);
            return me;
        }
    }

    /** Caller holds the lock. */
    private static void save(Me me) {
        try {
            JSONObject o = new JSONObject();
            o.put("dev", me.device);
            o.put("at", me.joined);
            o.put("w", SpiderKeys.wrap(SpiderControl.concat(me.signing, me.opening)));
            prefs().edit().putString("me_" + me.uid, o.toString()).apply();
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    // ---- numbers -------------------------------------------------------------------------------------------------

    /** What the server knows an account by. */
    static byte[] personOf(long uid) {
        return Arrays.copyOf(SpiderControl.sha256("spidergram/people/1".getBytes(StandardCharsets.US_ASCII), SpiderControl.longBytes(uid)), 16);
    }

    /** Which of the counters of the map is this person's. Some thousand people share one. */
    static int bucketOf(byte[] person) {
        return ((person[0] & 0xff) << 8 | person[1] & 0xff) >> 5;
    }

    /** What Telegram has to sign: these keys belong to the account that opens the Mini App. */
    static String startParam(Me me) {
        return Base64.encodeToString(SpiderControl.sha256("spidergram/join/1".getBytes(StandardCharsets.US_ASCII), SpiderControl.longBytes(me.device),
                me.signingPublic, me.openingPublic), Base64.URL_SAFE | Base64.NO_PADDING | Base64.NO_WRAP);
    }

    // ---- others --------------------------------------------------------------------------------------------------

    static final class Device {
        final long id;
        final byte[] signing;
        final byte[] opening;

        Device(long id, byte[] signing, byte[] opening) {
            this.id = id;
            this.signing = signing;
            this.opening = opening;
        }
    }

    /** What the server says about a person who takes part. */
    static final class Card {
        final long uid;
        final ArrayList<Device> devices = new ArrayList<>();
        final byte[] look;

        Card(long uid, byte[] devs, byte[] look) {
            this.uid = uid;
            this.look = look == null || look.length == 0 ? null : look;
            ByteBuffer b = ByteBuffer.wrap(devs);
            while (b.remaining() >= DEVICE_BYTES) {
                long id = b.getLong();
                b.getInt(); // when it joined
                byte[] signing = new byte[32];
                byte[] opening = new byte[32];
                b.get(signing).get(opening);
                devices.add(new Device(id, signing, opening));
            }
        }

        Device device(long id) {
            for (Device d : devices) {
                if (d.id == id) {
                    return d;
                }
            }
            return null;
        }
    }

    private static boolean opened;
    /** Null if it cannot be opened: then all this lives until the app is closed. */
    private static SQLiteDatabase database;
    private static final HashMap<Long, Card> cards = new HashMap<>();
    private static byte[] map = new byte[0];
    private static int mapVersion;
    private static long cursor;

    /** People the app has just heard of; they may take part. */
    private static final HashSet<Long> met = new HashSet<>();
    private static boolean meetEverybody = true;

    /** Caller holds the lock. */
    static SQLiteDatabase database() {
        if (opened) {
            return database;
        }
        opened = true;
        try {
            SQLiteDatabase db = SQLiteDatabase.openDatabase(new File(ApplicationLoader.getFilesDirFixed(), FILE).getAbsolutePath(), null,
                    SQLiteDatabase.CREATE_IF_NECESSARY | SQLiteDatabase.ENABLE_WRITE_AHEAD_LOGGING);
            db.execSQL("CREATE TABLE IF NOT EXISTS people(uid INTEGER PRIMARY KEY, count INTEGER, devs BLOB, look BLOB)");
            db.execSQL("CREATE TABLE IF NOT EXISTS state(k TEXT PRIMARY KEY, n INTEGER, d BLOB)");
            SpiderNotes.create(db);
            database = db;
            try (Cursor c = db.rawQuery("SELECT uid, devs, look FROM people WHERE devs IS NOT NULL", null)) {
                while (c.moveToNext()) {
                    cards.put(c.getLong(0), new Card(c.getLong(0), c.getBlob(1), c.isNull(2) ? null : c.getBlob(2)));
                }
            }
            try (Cursor c = db.rawQuery("SELECT k, n, d FROM state", null)) {
                while (c.moveToNext()) {
                    if ("map".equals(c.getString(0))) {
                        mapVersion = c.getInt(1);
                        map = c.isNull(2) ? map : c.getBlob(2);
                    } else if ("cursor".equals(c.getString(0))) {
                        cursor = c.getLong(1);
                    }
                }
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
        return database;
    }

    /** Caller holds the lock. */
    private static void saveState(String key, long number, byte[] data) {
        if (database() != null) {
            database.execSQL("INSERT OR REPLACE INTO state(k, n, d) VALUES(?, ?, ?)", new Object[]{key, number, data});
        }
    }

    /** Null if this person does not take part, or this phone does not know it yet ({@link #want}). */
    static Card cardOf(long uid) {
        synchronized (lock) {
            database();
            return cards.get(uid);
        }
    }

    /** True if this person has Spidergram too, as far as this phone knows. */
    public static boolean knows(long uid) {
        return uid > 0 && enabled() && cardOf(uid) != null;
    }

    /** MessagesController.putUser: somebody the app shows, or is about to. */
    public static void meet(long uid) {
        synchronized (met) {
            if (met.size() < 20_000) {
                met.add(uid);
            }
        }
    }

    /** This person's card is needed now. */
    static void want(long uid) {
        meet(uid);
        wake(300);
    }

    // ---- the loop ------------------------------------------------------------------------------------------------

    private static volatile boolean started;
    /** When tick comes next, by the clock of the queue; 0 = it does not, or it is running. Under the lock of tick. */
    private static long wakeAtMs;
    private static long lastPollMs;
    private static long expectMs;
    private static int failures;
    private static long restUntilMs;

    /** LaunchActivity.onResume: the app is on the screen. */
    public static void onAppResumed() {
        started = true;
        restUntilMs = 0;
        wake(500);
    }

    /** Look what is new after so many milliseconds. */
    static void wake(long delayMs) {
        if (!started) {
            return;
        }
        final long at = SystemClock.uptimeMillis() + delayMs;
        synchronized (tick) {
            if (wakeAtMs != 0 && wakeAtMs <= at) {
                return; // it comes sooner than that: a note that wants to go out does not wait for the next question
            }
            wakeAtMs = at;
            queue.cancelRunnable(tick);
            queue.postRunnable(tick, delayMs);
        }
    }

    /** Something that has to do with the database, or with the server: on this class's own queue. */
    static void run(Runnable what) {
        queue.postRunnable(what);
    }

    /** Something may have been written about a message that has just come. */
    static void expect() {
        long now = System.currentTimeMillis();
        if (now > expectMs) {
            expectMs = now + 2_500;
            wake(2_500);
        }
    }

    private static void tick() {
        synchronized (tick) {
            wakeAtMs = 0;
        }
        long next = POLL_MS;
        try {
            next = tickInternal();
        } catch (Throwable e) {
            FileLog.e(e);
            failures = Math.min(failures + 1, 4);
            next = POLL_MS << failures;
        }
        if (next > 0) {
            wake(next);
        }
    }

    /** In how many milliseconds to come back; 0 = not by itself. */
    private static long tickInternal() throws Exception {
        if (ApplicationLoader.mainInterfacePaused) {
            try {
                if (enabled()) {
                    // Chosen right before leaving the app: the others need not wait until it is opened again.
                    SpiderNotes.post();
                    SpiderLook.publish();
                }
            } catch (Throwable e) {
                FileLog.e(e);
            }
            return 0; // onAppResumed starts it again
        }
        leaveIfAsked();
        if (!enabled()) {
            return 0;
        }
        long now = System.currentTimeMillis();
        if (now < restUntilMs) {
            return restUntilMs - now;
        }
        boolean any = false;
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            long uid = UserConfig.getInstance(a).isClientActivated() ? SpiderKeys.uidOf(a) : 0;
            if (uid == 0) {
                continue;
            }
            join(a, uid);
            any |= on(uid);
        }
        if (!any) {
            return POLL_MS;
        }
        long early = lastPollMs + MIN_GAP_MS - now;
        if (early > 0 && early <= MIN_GAP_MS) {
            return early;
        }
        lastPollMs = now;
        SpiderNotes.post();
        SpiderLook.publish();
        boolean more = poll();
        askAboutPeople();
        failures = 0;
        return more ? 200 : SpiderNotes.isChatWithNotesOpen() ? OPEN_POLL_MS : POLL_MS;
    }

    /** One question to our server; null if it did not answer with 200, status[0] then says with what. */
    static JSONObject ask(JSONObject request, int[] status) throws Exception {
        return SpiderRelay.exchange(request, status);
    }

    static JSONObject ask(JSONObject request) throws Exception {
        int[] status = new int[1];
        JSONObject answer = ask(request, status);
        if (answer == null) {
            throw new java.io.IOException("HTTP " + status[0]);
        }
        return answer;
    }

    private static boolean poll() throws Exception {
        JSONObject r = new JSONObject();
        r.put("op", "poll");
        r.put("boxes", new JSONArray());
        synchronized (lock) {
            database();
            r.put("notes", cursor);
            r.put("map", mapVersion);
        }
        JSONObject answer = ask(r);
        JSONObject m = answer.optJSONObject("map");
        if (m != null) {
            byte[] counters = Base64.decode(m.optString("d"), Base64.DEFAULT);
            synchronized (lock) {
                map = counters;
                mapVersion = m.optInt("v");
                saveState("map", mapVersion, counters);
            }
            meetEverybody = true;
        }
        JSONObject notes = answer.optJSONObject("notes");
        if (notes == null) {
            return false;
        }
        long last = notes.optLong("last");
        long at = cursor > last ? 0 : cursor; // the box was reset on the server: from the beginning
        ArrayList<byte[]> items = new ArrayList<>();
        JSONArray got = notes.optJSONArray("items");
        for (int i = 0; got != null && i < got.length(); i++) {
            JSONObject it = got.optJSONObject(i);
            if (it != null) {
                items.add(Base64.decode(it.optString("d"), Base64.DEFAULT));
                at = Math.max(at, it.optLong("s"));
            }
        }
        at = Math.max(at, notes.optLong("upto"));
        SpiderNotes.onArrived(items);
        synchronized (lock) {
            if (at != cursor) {
                cursor = at;
                saveState("cursor", at, null);
            }
        }
        return answer.optBoolean("more");
    }

    // ---- who takes part ------------------------------------------------------------------------------------------

    private static void askAboutPeople() throws Exception {
        HashSet<Long> look = new HashSet<>();
        if (meetEverybody) {
            meetEverybody = false;
            for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
                if (UserConfig.getInstance(a).isClientActivated()) {
                    look.add(SpiderKeys.uidOf(a)); // other phones of the same person
                    look.addAll(MessagesController.getInstance(a).getUsers().keySet());
                }
            }
            synchronized (lock) {
                look.addAll(cards.keySet());
            }
        }
        synchronized (met) {
            look.addAll(met);
            met.clear();
        }
        ArrayList<Long> ask = new ArrayList<>();
        HashMap<Long, Integer> counts = new HashMap<>();
        ArrayList<Long> gone = new ArrayList<>();
        synchronized (lock) {
            for (long uid : look) {
                int bucket = bucketOf(personOf(uid));
                int count = bucket < map.length ? map[bucket] & 0xff : 0;
                if (count == 0) {
                    if (cards.containsKey(uid)) {
                        gone.add(uid);
                    }
                } else if (countOf(uid) != count) {
                    ask.add(uid);
                    counts.put(uid, count);
                }
            }
            for (long uid : gone) {
                setCard(uid, 0, null, null);
            }
        }
        HashSet<Long> changed = new HashSet<>(gone);
        for (int from = 0; from < ask.size(); from += MAX_ASK) {
            List<Long> part = ask.subList(from, Math.min(ask.size(), from + MAX_ASK));
            JSONArray ids = new JSONArray();
            for (long uid : part) {
                ids.put(SpiderControl.toHex(personOf(uid)));
            }
            JSONObject r = new JSONObject();
            r.put("op", "who");
            r.put("ids", ids);
            JSONArray who;
            try {
                who = ask(r).getJSONArray("who");
            } catch (Exception e) {
                synchronized (met) {
                    met.addAll(ask.subList(from, ask.size())); // next time
                }
                throw e;
            }
            synchronized (lock) {
                for (int i = 0; i < part.size() && i < who.length(); i++) {
                    long uid = part.get(i);
                    JSONObject o = who.optJSONObject(i);
                    byte[] devs = o == null ? null : Base64.decode(o.optString("d"), Base64.DEFAULT);
                    byte[] l = o == null ? null : Base64.decode(o.optString("l"), Base64.DEFAULT);
                    if (setCard(uid, counts.get(uid), devs, l)) {
                        changed.add(uid);
                    }
                }
            }
        }
        if (!changed.isEmpty()) {
            SpiderNotes.onCards(changed);
            SpiderLook.onCards(changed);
        }
    }

    /** What the server says about this one person right now; null if he does not take part. */
    static Card askAbout(long uid) throws Exception {
        JSONArray who = ask(new JSONObject().put("op", "who").put("ids", new JSONArray().put(SpiderControl.toHex(personOf(uid))))).getJSONArray("who");
        JSONObject o = who.optJSONObject(0);
        byte[] devs = o == null ? new byte[0] : Base64.decode(o.optString("d"), Base64.DEFAULT);
        return devs.length < DEVICE_BYTES ? null : new Card(uid, devs, Base64.decode(o.optString("l"), Base64.DEFAULT));
    }

    /** What the counter said when this phone asked about this person; -1 = never asked. Caller holds the lock. */
    private static int countOf(long uid) {
        if (database() == null) {
            return -1;
        }
        try (Cursor c = database.rawQuery("SELECT count FROM people WHERE uid = " + uid, null)) {
            return c.moveToNext() ? c.getInt(0) : -1;
        }
    }

    /** True if something about this person has changed. Caller holds the lock. */
    private static boolean setCard(long uid, int count, byte[] devs, byte[] look) {
        if (devs != null && devs.length < DEVICE_BYTES) {
            devs = null;
        }
        Card before = cards.get(uid);
        Card now = devs == null ? null : new Card(uid, devs, look);
        if (now == null) {
            cards.remove(uid);
        } else {
            cards.put(uid, now);
        }
        if (database() != null) {
            if (count == 0) {
                database.execSQL("DELETE FROM people WHERE uid = " + uid);
            } else {
                database.execSQL("INSERT OR REPLACE INTO people(uid, count, devs, look) VALUES(?, ?, ?, ?)", new Object[]{uid, count, devs, now == null ? null : now.look});
            }
        }
        if (before == null || now == null) {
            return before != now;
        }
        if (!Arrays.equals(before.look, now.look) || before.devices.size() != now.devices.size()) {
            return true;
        }
        for (Device d : now.devices) {
            Device old = before.device(d.id);
            if (old == null || !Arrays.equals(old.signing, d.signing) || !Arrays.equals(old.opening, d.opening)) {
                return true;
            }
        }
        return false;
    }

    // ---- joining -------------------------------------------------------------------------------------------------

    private static void join(final int account, final long uid) throws Exception {
        final Me me;
        long now = System.currentTimeMillis();
        synchronized (lock) {
            me = me(uid);
            boolean due = !isIn(me) || clock() - me.joined > JOIN_AGAIN;
            long wait = me.failures == 0 ? JOIN_TIMEOUT_MS : Math.min(24 * 3600_000L, 300_000L << Math.min(me.failures, 10));
            if (!due || me.triedMs != 0 && now - me.triedMs < wait && now >= me.triedMs) {
                return;
            }
        }
        if (ConnectionsManager.getInstance(account).getConnectionState() != ConnectionsManager.ConnectionStateConnected) {
            return;
        }
        String bot = ask(new JSONObject().put("op", "join")).optString("bot");
        if (TextUtils.isEmpty(bot)) {
            restUntilMs = now + REST_MS; // the server does not take anybody in for now
            return;
        }
        final Me keys = keysOf(uid, true);
        if (keys == null) {
            return;
        }
        synchronized (lock) {
            me.triedMs = now;
            me.failures++; // until it has worked
        }
        TLRPC.TL_contacts_resolveUsername find = new TLRPC.TL_contacts_resolveUsername();
        find.username = bot;
        ConnectionsManager.getInstance(account).sendRequest(find, (response, error) -> {
            TLRPC.User user = null;
            if (response instanceof TLRPC.TL_contacts_resolvedPeer) {
                for (TLRPC.User u : ((TLRPC.TL_contacts_resolvedPeer) response).users) {
                    if (u != null && u.bot && ((TLRPC.TL_contacts_resolvedPeer) response).peer.user_id == u.id) {
                        user = u;
                    }
                }
            }
            if (user != null) {
                requestProof(account, keys, user);
            }
        });
    }

    private static void requestProof(final int account, final Me me, final TLRPC.User bot) {
        TLRPC.TL_messages_requestMainWebView r = new TLRPC.TL_messages_requestMainWebView();
        r.bot = new TLRPC.TL_inputUser();
        r.bot.user_id = bot.id;
        r.bot.access_hash = bot.access_hash;
        final TLRPC.TL_inputPeerUser peer = new TLRPC.TL_inputPeerUser();
        peer.user_id = bot.id;
        peer.access_hash = bot.access_hash;
        r.peer = peer;
        r.start_param = startParam(me);
        r.flags |= 2;
        r.platform = "android";
        ConnectionsManager.getInstance(account).sendRequest(r, (response, error) -> {
            // The page itself is not opened: only what Telegram has signed for it is needed.
            final String proof = response instanceof TLRPC.TL_webViewResultUrl ? proofIn(((TLRPC.TL_webViewResultUrl) response).url) : null;
            if (proof == null) {
                return;
            }
            queue.postRunnable(() -> {
                try {
                    prove(me, proof);
                } catch (Throwable e) {
                    FileLog.e(e);
                }
            });
            // Nor should it stand among the apps this person uses.
            TLRPC.TL_contacts_resetTopPeerRating forget = new TLRPC.TL_contacts_resetTopPeerRating();
            forget.category = new TLRPC.TL_topPeerCategoryBotsApp();
            forget.peer = peer;
            ConnectionsManager.getInstance(account).sendRequest(forget, (response2, error2) -> {
            });
        });
    }

    /** The signed data in the address of a Mini App's page. */
    static String proofIn(String url) {
        int at = url == null ? -1 : url.indexOf('#');
        if (at < 0) {
            return null;
        }
        for (String part : url.substring(at + 1).split("&")) {
            if (part.startsWith("tgWebAppData=")) {
                try {
                    return URLDecoder.decode(part.substring("tgWebAppData=".length()), "UTF-8");
                } catch (Exception e) {
                    FileLog.e(e);
                }
            }
        }
        return null;
    }

    private static void prove(Me me, String proof) throws Exception {
        JSONObject r = new JSONObject();
        r.put("op", "join");
        r.put("init", proof);
        r.put("dev", deviceName(me));
        r.put("ed", b64(me.signingPublic));
        r.put("x", b64(me.openingPublic));
        long at = ask(r).optLong("at");
        synchronized (lock) {
            me.joined = at;
            me.failures = 0;
            save(me);
        }
        SpiderLook.onSwitched();
        SpiderWalls.onSwitched();
        SpiderNotesUi.onSwitched();
        wake(100);
        AndroidUtilities.runOnUIThread(SpidergramUi::onCircle);
    }

    static String deviceName(Me me) {
        return SpiderControl.toHex(SpiderControl.longBytes(me.device));
    }

    static String b64(byte[] bytes) {
        return Base64.encodeToString(bytes, Base64.NO_WRAP);
    }

    /** The server does not know this device (any more): join anew. */
    static void onForgotten(long uid) {
        synchronized (lock) {
            Me me = me(uid);
            if (me.joined != 0 && me.signing != null) {
                me.joined = 0;
                me.triedMs = 0;
                save(me);
            }
        }
    }

    // ---- leaving -------------------------------------------------------------------------------------------------

    /** The switch in the settings. Off: this phone tells the server to forget it, and asks and shows nothing any more. */
    public static void setEnabled(boolean on) {
        synchronized (lock) {
            enabled = on;
            prefs().edit().putBoolean("off", !on).apply();
            restUntilMs = 0;
            for (Me me : mine.values()) {
                me.triedMs = 0;
                me.failures = 0;
            }
        }
        started = true;
        wake(100);
        SpiderLook.onSwitched();
        SpiderWalls.onSwitched();
        SpiderNotesUi.onSwitched();
        AndroidUtilities.runOnUIThread(SpidergramUi::onCircle);
    }

    private static void leaveIfAsked() throws Exception {
        if (enabled()) {
            return;
        }
        for (String key : new ArrayList<>(prefs().getAll().keySet())) {
            if (!key.startsWith("me_")) {
                continue;
            }
            long uid = Long.parseLong(key.substring(3));
            long at;
            synchronized (lock) {
                at = me(uid).joined;
            }
            Me me = at == 0 ? null : keysOf(uid, false);
            if (me != null) {
                leave(me);
            }
        }
    }

    private static void leave(Me me) throws Exception {
        byte[] person = personOf(me.uid);
        long now = clock(); // an old one would not be taken
        JSONObject r = new JSONObject();
        r.put("op", "leave");
        r.put("h", SpiderControl.toHex(person));
        r.put("dev", deviceName(me));
        r.put("at", now);
        r.put("sig", b64(me.sign("spidergram/leave/1", person, SpiderControl.longBytes(me.device), SpiderControl.longBytes(now))));
        ask(r);
        synchronized (lock) {
            me.joined = 0;
            save(me);
        }
    }

    /** The account has been logged out on this phone. */
    static void forgetAccount(long uid) {
        if (uid == 0) {
            return;
        }
        final Me me;
        synchronized (lock) {
            me = me(uid).joined == 0 ? null : keysOf(uid, false);
            mine.remove(uid);
            prefs().edit().remove("me_" + uid).apply();
        }
        SpiderNotes.forgetAccount(uid);
        SpiderLook.forgetAccount(uid);
        SpiderWalls.forgetAccount(uid);
        if (me != null) {
            queue.postRunnable(() -> {
                try {
                    leave(me);
                } catch (Throwable e) {
                    FileLog.e(e); // it goes by itself after 100 days
                }
                prefs().edit().remove("me_" + uid).apply();
            });
        }
    }

    static Collection<Me> joined() {
        ArrayList<Me> out = new ArrayList<>();
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            long uid = UserConfig.getInstance(a).isClientActivated() ? SpiderKeys.uidOf(a) : 0;
            Me me = uid == 0 || !on(uid) ? null : keysOf(uid, false);
            if (me != null) {
                out.add(me);
            }
        }
        return out;
    }

    static Map<Long, Card> known() {
        synchronized (lock) {
            database();
            return new HashMap<>(cards);
        }
    }
}
