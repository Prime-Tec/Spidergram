/*
 * Spidergram: end-to-end encryption for chosen Telegram group chats.
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.UserConfig;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * Group keys, one or more per chat, isolated per logged-in Telegram account ({@code ownerUid}).
 * The newest key of a chat encrypts what is sent, every key of the chat decrypts. Keys live in
 * app-private preferences, wrapped by an AES key that never leaves the Android Keystore. Reads are
 * lock-free (copy-on-write snapshots), because the message deserializer asks for keys on network and
 * storage threads.
 */
public final class SpiderKeys {

    public static final String EXPORT_PREFIX = "spidergram1:";

    private static final String PREFS = "spidergram";
    /** Legacy v1 keys (unscoped by account). Migrated once into {@link #PREFS_V2}. */
    private static final String PREFS_CHATS = "chats";
    private static final String PREFS_PRUNED = "pruned";
    private static final String PREFS_PLAIN_TOPICS = "plainTopics";
    /** Per-account storage: {"ownerUid": {"chats": {...}, "pruned": [...], "plainTopics": {...}}}. */
    private static final String PREFS_V2 = "chats_v2";
    private static final String KEYSTORE = "AndroidKeyStore";
    private static final String WRAP_ALIAS = "spidergram-wrap";
    private static final String WRAPPED = "k1:";
    private static final String PLAIN = "p1:";

    /**
     * Keys older than this are deleted (each chat's newest key is always kept). Messages already
     * decrypted stay readable from the app's local cache; the copies on Telegram's servers become
     * unreadable for good, even to someone who steals the keys later.
     */
    public static final long KEEP_SECONDS = 90L * 24 * 3600;
    private static final int MAX_PRUNED_IDS = 2000;

    /** Identifies one chat belonging to one account on this phone. */
    public static final class ChatRef {
        public final long ownerUid;
        public final long dialogId;

        public ChatRef(long ownerUid, long dialogId) {
            this.ownerUid = ownerUid;
            this.dialogId = dialogId;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof ChatRef)) {
                return false;
            }
            ChatRef other = (ChatRef) o;
            return ownerUid == other.ownerUid && dialogId == other.dialogId;
        }

        @Override
        public int hashCode() {
            return (int) (ownerUid * 31L ^ dialogId);
        }
    }

    public static final class Key {
        public final long ownerUid;
        public final long dialogId;
        public final int keyId;
        /** Unix time the key was created; the newest key of a chat is the one used for sending. */
        public final long created;
        final byte[] secret;
        final byte[] aeadKey;
        /** As it lies in the storage. It is encrypted once: the Android Keystore is slow, and there may be hundreds of keys. */
        private volatile String stored;

        Key(long ownerUid, long dialogId, byte[] secret, long created) {
            this.ownerUid = ownerUid;
            this.dialogId = dialogId;
            this.secret = secret;
            this.created = created;
            this.keyId = ByteBuffer.wrap(SpiderCrypto.hkdf(secret, null, label("key-id"), 4)).getInt();
            this.aeadKey = SpiderCrypto.hkdf(secret, null, label("aead"), SpiderCrypto.KEY_BYTES);
        }

        /** The same secret with another time, or one that has just been read from the storage. */
        Key(long ownerUid, long dialogId, byte[] secret, long created, String stored) {
            this(ownerUid, dialogId, secret, created);
            this.stored = isWrapped(stored) ? stored : null;
        }

        /** Best called before the lock of this class is taken. */
        String stored() {
            String s = stored;
            if (s == null) {
                s = wrap(secret);
                if (isWrapped(s)) {
                    stored = s; // else the Keystore did not answer: another time
                }
            }
            return s;
        }
    }

    private static boolean isWrapped(String stored) {
        return stored != null && stored.startsWith(WRAPPED);
    }

    private static final class Chat {
        final boolean send;
        final List<Key> keys; // newest first

        Chat(boolean send, List<Key> keys) {
            this.send = send;
            this.keys = Collections.unmodifiableList(keys);
        }
    }

    private static final class AccountKeys {
        final Map<Long, Chat> chats;
        final Map<Integer, Key> byId;
        final Set<Integer> pruned;
        final Map<Long, Set<Long>> plainTopics;
        /** Keys readable for decryption but never used to encrypt outgoing messages (e.g. epochs shared with unconfirmed devices). */
        final Set<Integer> readOnly;

        AccountKeys(Map<Long, Chat> chats, Set<Integer> pruned, Map<Long, Set<Long>> plainTopics) {
            this(chats, pruned, plainTopics, Collections.<Integer>emptySet());
        }

        AccountKeys(Map<Long, Chat> chats, Set<Integer> pruned, Map<Long, Set<Long>> plainTopics, Set<Integer> readOnly) {
            Map<Integer, Key> ids = new HashMap<>();
            for (Chat chat : chats.values()) {
                for (Key k : chat.keys) {
                    ids.put(k.keyId, k);
                }
            }
            this.chats = Collections.unmodifiableMap(chats);
            this.byId = Collections.unmodifiableMap(ids);
            this.pruned = Collections.unmodifiableSet(pruned);
            this.plainTopics = Collections.unmodifiableMap(plainTopics);
            this.readOnly = Collections.unmodifiableSet(readOnly == null ? Collections.<Integer>emptySet() : readOnly);
        }

        boolean isEmpty() {
            return chats.isEmpty() && pruned.isEmpty() && plainTopics.isEmpty() && readOnly.isEmpty();
        }
    }

    private static final AccountKeys EMPTY_ACCOUNT = new AccountKeys(
            Collections.<Long, Chat>emptyMap(),
            Collections.<Integer>emptySet(),
            Collections.<Long, Set<Long>>emptyMap());

    /**
     * Stored keys the Android Keystore could not open this time: ownerUid -> dialogId -> the items as they are
     * stored. They stay in the storage and are tried again ({@link #retryUnreadable}): a Keystore that
     * fails for a moment must not cost the chat its keys. Guarded by the class lock.
     */
    private static final Map<Long, Map<Long, JSONArray>> unreadable = new HashMap<>();
    private static long unreadableTriedAt;
    private static final long UNREADABLE_RETRY_MS = 60_000;

    private static volatile boolean loaded;
    private static volatile Map<Long, AccountKeys> accounts = Collections.emptyMap();
    private static volatile boolean anyKeys;

    private SpiderKeys() {
    }

    private static byte[] label(String name) {
        return ("spidergram/1/" + name).getBytes(StandardCharsets.US_ASCII);
    }

    /** The Telegram user id of an account slot, or 0 if not logged in / invalid. */
    public static long uidOf(int account) {
        if (account < 0 || account >= UserConfig.MAX_ACCOUNT_COUNT) {
            return 0;
        }
        try {
            return UserConfig.getInstance(account).getClientUserId();
        } catch (Throwable e) {
            return 0;
        }
    }

    /** Stable string key for maps shared across accounts. */
    static String chatKey(long ownerUid, long dialogId) {
        return ownerUid + ":" + dialogId;
    }

    /** Best-effort owner lookup for one-time migration of legacy dialogId-only storage. */
    static long legacyOwnerOf(long dialogId) {
        try {
            String rawAuto = prefs().getString("auto", null);
            if (rawAuto != null) {
                JSONObject auto = new JSONObject(rawAuto);
                String direct = Long.toString(dialogId);
                if (auto.has(direct)) {
                    long u = auto.getJSONObject(direct).optLong("uid");
                    if (u != 0) {
                        return u;
                    }
                }
                String suffix = ":" + dialogId;
                for (Iterator<String> it = auto.keys(); it.hasNext(); ) {
                    String k = it.next();
                    if (k.endsWith(suffix)) {
                        long u = auto.getJSONObject(k).optLong("uid");
                        if (u != 0) {
                            return u;
                        }
                    }
                }
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
        return defaultOwnerUid();
    }

    static long defaultOwnerUid() {
        long uid = uidOf(UserConfig.selectedAccount);
        if (uid != 0) {
            return uid;
        }
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            long u = uidOf(a);
            if (u != 0) {
                return u;
            }
        }
        try {
            String rawIds = prefs().getString("identities", null);
            if (rawIds != null) {
                JSONObject ids = new JSONObject(rawIds);
                Iterator<String> it = ids.keys();
                if (it.hasNext()) {
                    return Long.parseLong(it.next());
                }
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
        return 0;
    }

    private static AccountKeys of(long ownerUid) {
        if (ownerUid == 0) {
            return EMPTY_ACCOUNT;
        }
        ensureLoaded();
        AccountKeys ak = accounts.get(ownerUid);
        return ak == null ? EMPTY_ACCOUNT : ak;
    }

    // ---- reads (any thread) ---------------------------------------------------------------------

    public static boolean hasAny() {
        ensureLoaded();
        return anyKeys || SpiderV2Manager.hasAnyV2();
    }

    static boolean hasAny(long ownerUid) {
        return !of(ownerUid).byId.isEmpty() || SpiderV2Manager.hasAnyV2(ownerUid);
    }

    public static Key byId(long ownerUid, int keyId) {
        return of(ownerUid).byId.get(keyId);
    }

    /** All keys matching this keyId across logged-in accounts (used where only the document/draft is known). */
    static List<Key> allById(int keyId) {
        ensureLoaded();
        List<Key> out = null;
        for (AccountKeys ak : accounts.values()) {
            Key k = ak.byId.get(keyId);
            if (k != null) {
                if (out == null) {
                    out = new ArrayList<>(2);
                }
                out.add(k);
            }
        }
        return out == null ? Collections.<Key>emptyList() : out;
    }

    public static boolean hasKeys(int account, long dialogId) {
        return hasKeysForUid(uidOf(account), dialogId);
    }

    /** True if this chat still holds legacy v1 keys in SpiderKeys (does NOT query SpiderV2Manager). */
    static boolean hasLegacyV1KeysForUid(long ownerUid, long dialogId) {
        Chat chat = of(ownerUid).chats.get(dialogId);
        return chat != null && !chat.keys.isEmpty();
    }

    public static boolean hasKeysForUid(long ownerUid, long dialogId) {
        return hasLegacyV1KeysForUid(ownerUid, dialogId) || SpiderV2Manager.hasLiveV2Epochs(ownerUid, dialogId);
    }

    /**
     * True ONLY if this chat currently has a key/epoch that can actually encrypt an outgoing message.
     * In a v2 chat, lingering legacy v1 keys NEVER count as a sendable key.
     */
    static boolean hasSendableKeyForUid(long ownerUid, long dialogId) {
        if (ownerUid == 0 || dialogId == 0) {
            return false;
        }
        if (SpiderV2Manager.isV2Chat(ownerUid, dialogId)) {
            return SpiderV2Manager.hasSendableV2Epoch(ownerUid, dialogId);
        }
        return hasLegacyV1KeysForUid(ownerUid, dialogId);
    }

    /** True if the user explicitly switched sending encryption off for this chat (chat.send == false). */
    static boolean isSendExplicitlyDisabled(long ownerUid, long dialogId) {
        Chat chat = of(ownerUid).chats.get(dialogId);
        return chat != null && !chat.send;
    }

    public static boolean isSendEnabled(long ownerUid, long dialogId) {
        Chat chat = of(ownerUid).chats.get(dialogId);
        if (SpiderV2Manager.isV2Chat(ownerUid, dialogId)) {
            if (chat != null && !chat.send) {
                return false;
            }
            return SpiderAuto.isAuto(ownerUid, dialogId) || SpiderV2Manager.hasLiveV2Epochs(ownerUid, dialogId);
        }
        if (chat != null) {
            return chat.send && !chat.keys.isEmpty();
        }
        return false;
    }

    /** True if this chat can currently send encrypted (via v2 epoch OR legacy v1 key) in the given topic. */
    public static boolean canSendEncrypted(long ownerUid, long dialogId, long topicId) {
        if (ownerUid == 0 || dialogId == 0) {
            return false;
        }
        boolean alwaysEnc = SpiderSecurityPrefs.effective(ownerUid, dialogId).alwaysEncrypt;
        if (!alwaysEnc && isTopicPlain(ownerUid, dialogId, topicId)) {
            return false;
        }
        if (SpiderV2Manager.isV2Chat(ownerUid, dialogId)) {
            Chat chat = of(ownerUid).chats.get(dialogId);
            if (chat != null && !chat.send && !alwaysEnc) {
                return false;
            }
            return SpiderV2Manager.hasSendableV2Epoch(ownerUid, dialogId);
        }
        return currentForSending(ownerUid, dialogId, topicId) != null;
    }

    /** Removes all legacy v1 keys for a chat that has migrated to v2 and finished archive backfill (keeps plainTopics/send flags). */
    static synchronized void pruneAllForV2Chat(long ownerUid, long dialogId) {
        if (ownerUid == 0 || dialogId == 0) {
            return;
        }
        ensureLoaded();
        AccountKeys ak = accounts.get(ownerUid);
        Chat chat = ak == null ? null : ak.chats.get(dialogId);
        if (chat == null || chat.keys.isEmpty()) {
            return;
        }
        LinkedHashSet<Integer> nextPruned = new LinkedHashSet<>(ak.pruned);
        Set<Integer> nextRo = new HashSet<>(ak.readOnly);
        for (Key k : chat.keys) {
            nextPruned.add(k.keyId);
            nextRo.remove(k.keyId);
        }
        Iterator<Integer> it = nextPruned.iterator();
        while (nextPruned.size() > MAX_PRUNED_IDS && it.hasNext()) {
            it.next();
            it.remove();
        }
        Map<Long, Chat> nextChats = new HashMap<>(ak.chats);
        nextChats.put(dialogId, new Chat(chat.send, Collections.<Key>emptyList()));
        Map<Long, AccountKeys> nextAccounts = new HashMap<>(accounts);
        nextAccounts.put(ownerUid, new AccountKeys(nextChats, nextPruned, ak.plainTopics, nextRo));
        publish(nextAccounts);
    }

    /** The key outgoing messages of this chat are encrypted with, or null if sending is plain, v2, or only read-only epochs exist. */
    public static Key currentForSending(long ownerUid, long dialogId) {
        if (ownerUid == 0 || dialogId == 0) {
            return null;
        }
        if (SpiderV2Manager.isV2Chat(ownerUid, dialogId)) {
            return null; // v2 chats NEVER fall back to legacy v1 keys for sending
        }
        AccountKeys ak = of(ownerUid);
        Chat chat = ak.chats.get(dialogId);
        if (chat == null || chat.keys.isEmpty()) {
            return null;
        }
        boolean alwaysEnc = SpiderSecurityPrefs.effective(ownerUid, dialogId).alwaysEncrypt;
        if (!chat.send && !alwaysEnc) {
            return null;
        }
        for (Key k : chat.keys) {
            if (!ak.readOnly.contains(k.keyId)) {
                return k;
            }
        }
        return null;
    }

    /** Marks a key as read-only: still decrypts incoming messages, never used for sending. */
    public static synchronized void markReadOnlyForSending(long ownerUid, int keyId) {
        if (ownerUid == 0) {
            return;
        }
        ensureLoaded();
        AccountKeys ak = accounts.get(ownerUid);
        if (ak == null || ak.readOnly.contains(keyId)) {
            return;
        }
        Set<Integer> nextRo = new HashSet<>(ak.readOnly);
        nextRo.add(keyId);
        Map<Long, AccountKeys> nextAccounts = new HashMap<>(accounts);
        nextAccounts.put(ownerUid, new AccountKeys(ak.chats, ak.pruned, ak.plainTopics, nextRo));
        publish(nextAccounts);
    }

    public static boolean isReadOnlyForSending(long ownerUid, int keyId) {
        return of(ownerUid).readOnly.contains(keyId);
    }

    /** The sending key for one forum topic (0 = a chat without topics), or null if that topic sends plain. */
    public static Key currentForSending(long ownerUid, long dialogId, long topicId) {
        Key key = currentForSending(ownerUid, dialogId);
        if (key == null) {
            return null;
        }
        if (SpiderSecurityPrefs.effective(ownerUid, dialogId).alwaysEncrypt) {
            return key;
        }
        return !isTopicPlain(ownerUid, dialogId, topicId) ? key : null;
    }

    public static boolean isTopicPlain(long ownerUid, long dialogId, long topicId) {
        Set<Long> topics = of(ownerUid).plainTopics.get(dialogId);
        return topics != null && topics.contains(topicId);
    }

    /** True if some topic of this chat was switched to plain sending. */
    public static boolean hasPlainTopics(long ownerUid, long dialogId) {
        Set<Long> topics = of(ownerUid).plainTopics.get(dialogId);
        return topics != null && !topics.isEmpty();
    }

    /** Returns all plain-sending topic IDs for a chat (for A4 backup). */
    public static List<Long> plainTopicsOf(long ownerUid, long dialogId) {
        Set<Long> topics = of(ownerUid).plainTopics.get(dialogId);
        return topics == null || topics.isEmpty() ? Collections.<Long>emptyList() : new ArrayList<>(topics);
    }

    public static List<Key> keys(long ownerUid, long dialogId) {
        Chat chat = of(ownerUid).chats.get(dialogId);
        return chat == null ? Collections.<Key>emptyList() : chat.keys;
    }

    public static List<Key> keysForAccount(int account, long dialogId) {
        return keys(uidOf(account), dialogId);
    }

    /** Chats that have at least one key (v1 or v2) across all accounts (the backup channel polls their mailboxes). */
    static List<ChatRef> allEncryptedDialogs() {
        LinkedHashSet<ChatRef> out = new LinkedHashSet<>(dialogsWithKeys());
        out.addAll(SpiderV2Manager.v2DialogsForRelay());
        return new ArrayList<>(out);
    }

    /** Chats of this account in which the user has switched encryption off, with a key or without one yet. */
    static List<Long> switchedOff(long ownerUid) {
        List<Long> out = new ArrayList<>();
        for (Map.Entry<Long, Chat> e : of(ownerUid).chats.entrySet()) {
            if (!e.getValue().send) {
                out.add(e.getKey());
            }
        }
        return out;
    }

    /** Chats that have at least one legacy v1 key across all accounts. */
    static List<ChatRef> dialogsWithKeys() {
        ensureLoaded();
        List<ChatRef> out = new ArrayList<>();
        for (Map.Entry<Long, AccountKeys> ae : accounts.entrySet()) {
            long uid = ae.getKey();
            for (Map.Entry<Long, Chat> e : ae.getValue().chats.entrySet()) {
                if (!e.getValue().keys.isEmpty()) {
                    out.add(new ChatRef(uid, e.getKey()));
                }
            }
        }
        return out;
    }

    public static String export(Key key) {
        return EXPORT_PREFIX + Base64.encodeToString(key.secret, Base64.URL_SAFE | Base64.NO_PADDING | Base64.NO_WRAP);
    }

    /** Short code both sides can compare to be sure they hold the same key. */
    public static String fingerprint(Key key) {
        byte[] f = SpiderCrypto.hkdf(key.secret, null, label("fingerprint"), 6);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < f.length; i++) {
            if (i > 0 && i % 2 == 0) {
                sb.append('-');
            }
            sb.append(String.format(Locale.US, "%02X", f[i] & 0xff));
        }
        return sb.toString();
    }

    // ---- writes (UI / control threads) ----------------------------------------------------------

    public static Key generate(long ownerUid, long dialogId) {
        return generate(ownerUid, dialogId, now());
    }

    /** A new key, made at this moment. It is newer than every other key of the chat, whatever the clocks of their makers said. */
    static Key generate(long ownerUid, long dialogId, long now) {
        if (ownerUid == 0) {
            return null;
        }
        Key key;
        byte[] secret = SpiderCrypto.randomBytes(SpiderCrypto.KEY_BYTES);
        String stored = wrap(secret);
        synchronized (SpiderKeys.class) {
            List<Key> known = keys(ownerUid, dialogId);
            long created = known.isEmpty() ? now : Math.max(now, known.get(0).created + 1);
            key = new Key(ownerUid, dialogId, secret, created, stored);
            addKey(ownerUid, dialogId, key, false); // whether messages are encrypted is for the user to say, not for a new key
        }
        SpiderV2Manager.noteV1ChatKey(ownerUid, dialogId, key.keyId, key.aeadKey);
        return key;
    }

    /**
     * A key came from somebody who is not in the chat any more, so it must not stay its newest one (see
     * SpiderAuto): it moves back in time. It still reads what was written with it.
     */
    static synchronized void notNewerThan(long ownerUid, long dialogId, int keyId, long created) {
        ensureLoaded();
        AccountKeys ak = accounts.get(ownerUid);
        Chat chat = ak == null ? null : ak.chats.get(dialogId);
        if (chat == null) {
            return;
        }
        long limit = Math.max(1, created);
        boolean changed = false;
        List<Key> list = new ArrayList<>(chat.keys.size());
        for (Key k : chat.keys) {
            boolean later = k.keyId == keyId && k.created > limit;
            changed |= later;
            list.add(later ? new Key(ownerUid, dialogId, k.secret, limit, k.stored) : k);
        }
        if (!changed) {
            return;
        }
        Collections.sort(list, SpiderKeys::compareKeys);
        Map<Long, Chat> nextChats = new HashMap<>(ak.chats);
        nextChats.put(dialogId, new Chat(chat.send, list));
        Map<Long, AccountKeys> nextAccounts = new HashMap<>(accounts);
        nextAccounts.put(ownerUid, new AccountKeys(nextChats, ak.pruned, ak.plainTopics, ak.readOnly));
        publish(nextAccounts);
    }

    /**
     * Telegram turned a basic group into a supergroup, which is another chat with another id. Its keys are made
     * from those of the group, so every member's phone gets the same ones without asking anybody. Can be
     * repeated: only what is missing is added. Returns {old key id -> new key id}.
     */
    static synchronized Map<Integer, Integer> migrate(long ownerUid, long from, long to) {
        Map<Integer, Integer> ids = new HashMap<>();
        ensureLoaded();
        AccountKeys ak = ownerUid == 0 ? null : accounts.get(ownerUid);
        Chat old = ak == null ? null : ak.chats.get(from);
        if (old == null) {
            return ids;
        }
        Chat chat = ak.chats.get(to);
        List<Key> list = chat == null ? new ArrayList<>() : new ArrayList<>(chat.keys);
        boolean added = false;
        for (Key k : old.keys) {
            Key next = new Key(ownerUid, to, migratedSecret(k.secret, to), k.created);
            Key known = ak.byId.get(next.keyId);
            if (known != null ? known.dialogId != to : ak.pruned.contains(next.keyId)) {
                continue;
            }
            ids.put(k.keyId, next.keyId);
            if (known == null) {
                list.add(next);
                added = true;
            }
        }
        if (!added && (chat != null || old.send)) {
            return ids;
        }
        Collections.sort(list, SpiderKeys::compareKeys);
        Map<Long, Chat> nextChats = new HashMap<>(ak.chats);
        nextChats.put(to, new Chat(chat == null ? old.send : chat.send, list));
        Map<Long, Set<Long>> nextPlain = ak.plainTopics;
        if (chat == null && ak.plainTopics.containsKey(from)) {
            nextPlain = new HashMap<>(ak.plainTopics);
            nextPlain.put(to, ak.plainTopics.get(from)); // an open lock stays open
        }
        Map<Long, AccountKeys> nextAccounts = new HashMap<>(accounts);
        nextAccounts.put(ownerUid, new AccountKeys(nextChats, ak.pruned, nextPlain, ak.readOnly));
        publish(nextAccounts);
        return ids;
    }

    static byte[] migratedSecret(byte[] secret, long to) {
        return SpiderCrypto.hkdf(secret, null, label("supergroup:" + to), SpiderCrypto.KEY_BYTES);
    }

    /**
     * Adds a key that arrived through the automatic exchange. Keys are ordered by creation time,
     * so a newer key becomes the sending key and an older one is kept only for reading.
     * Returns null if the key belongs to another chat of this account or was already deleted by age.
     */
    static Key addEpoch(long ownerUid, long dialogId, byte[] secret, long created) {
        if (ownerUid == 0) {
            return null;
        }
        Key key = new Key(ownerUid, dialogId, secret, created);
        if (byId(ownerUid, key.keyId) == null) {
            key.stored();
        }
        synchronized (SpiderKeys.class) {
            ensureLoaded();
            AccountKeys ak = accounts.get(ownerUid);
            if (ak != null && ak.pruned.contains(key.keyId)) {
                return null; // deleted on purpose: someone sending it again must not bring it back
            }
            Key existing = ak == null ? null : ak.byId.get(key.keyId);
            if (existing != null) {
                return existing.dialogId == dialogId ? existing : null;
            }
            addKey(ownerUid, dialogId, key, false);
            pruneLocked();
        }
        SpiderV2Manager.noteV1ChatKey(ownerUid, dialogId, key.keyId, key.aeadKey);
        return key;
    }

    public static long now() {
        return SpiderV2Manager.serverNowSeconds(-1);
    }

    /** True if a key with this id was deleted because of its age for this account. */
    public static boolean wasPruned(long ownerUid, int keyId) {
        return of(ownerUid).pruned.contains(keyId);
    }

    /** Deletes keys older than {@link #KEEP_SECONDS}, except the newest key of each chat. */
    public static synchronized int prune() {
        ensureLoaded();
        return pruneLocked();
    }

    /** Caller holds the class lock. */
    private static int pruneLocked() {
        long cutoff = now() - KEEP_SECONDS;
        Map<Long, AccountKeys> nextAccounts = null;
        int totalGone = 0;
        for (Map.Entry<Long, AccountKeys> ae : accounts.entrySet()) {
            long uid = ae.getKey();
            AccountKeys ak = ae.getValue();
            Map<Long, Chat> nextChats = null;
            List<Integer> gone = new ArrayList<>();
            for (Map.Entry<Long, Chat> e : ak.chats.entrySet()) {
                long dialogId = e.getKey();
                Chat chat = e.getValue();
                // Item 11: Never prune old keys for a chat until its local archive backfill is complete and healthy.
                if (!SpiderArchive.isDialogBackfillComplete(uid, dialogId)) {
                    continue;
                }
                List<Key> kept = new ArrayList<>();
                boolean keptSendable = false;
                for (int i = 0; i < chat.keys.size(); i++) {
                    Key k = chat.keys.get(i);
                    boolean isSendable = !ak.readOnly.contains(k.keyId);
                    boolean keepNewestSendable = isSendable && !keptSendable;
                    if (i > 0 && !keepNewestSendable && k.created > 0 && k.created < cutoff) {
                        gone.add(k.keyId);
                    } else {
                        kept.add(k);
                        if (isSendable) {
                            keptSendable = true;
                        }
                    }
                }
                if (kept.size() != chat.keys.size()) {
                    if (nextChats == null) {
                        nextChats = new HashMap<>(ak.chats);
                    }
                    nextChats.put(e.getKey(), new Chat(chat.send, kept));
                }
            }
            if (nextChats == null) {
                continue;
            }
            LinkedHashSet<Integer> ids = new LinkedHashSet<>(ak.pruned);
            ids.addAll(gone);
            Iterator<Integer> it = ids.iterator();
            while (ids.size() > MAX_PRUNED_IDS && it.hasNext()) {
                it.next();
                it.remove();
            }
            Set<Integer> nextRo = new HashSet<>(ak.readOnly);
            nextRo.removeAll(gone);
            if (nextAccounts == null) {
                nextAccounts = new HashMap<>(accounts);
            }
            nextAccounts.put(uid, new AccountKeys(nextChats, ids, ak.plainTopics, nextRo));
            totalGone += gone.size();
        }
        if (nextAccounts == null) {
            return 0;
        }
        publish(nextAccounts);
        return totalGone;
    }

    /** Adds a key received from a friend; it becomes the key used for sending. */
    public static synchronized Key importKey(long ownerUid, long dialogId, String text) {
        byte[] secret = parseExport(text);
        if (secret == null || ownerUid == 0) {
            throw new IllegalArgumentException("format");
        }
        ensureLoaded();
        AccountKeys ak = accounts.get(ownerUid);
        Key key = new Key(ownerUid, dialogId, secret, now());
        Key existing = ak == null ? null : ak.byId.get(key.keyId);
        if (existing != null && existing.dialogId != dialogId) {
            throw new IllegalStateException("other_chat");
        }
        if (existing != null) {
            return existing;
        }
        addKey(ownerUid, dialogId, key, true);
        return key;
    }

    public static synchronized void setSendEnabled(long ownerUid, long dialogId, boolean send) {
        if (ownerUid == 0) {
            return;
        }
        ensureLoaded();
        AccountKeys ak = accounts.get(ownerUid);
        Chat chat = ak == null ? null : ak.chats.get(dialogId);
        if (chat == null && (send || dialogId == 0)) {
            return; // on is how a chat starts
        }
        if (ak == null) {
            ak = EMPTY_ACCOUNT;
        }
        // Off is remembered before there is a key: the key that comes later does not turn it on.
        Map<Long, Chat> nextChats = new HashMap<>(ak.chats);
        nextChats.put(dialogId, new Chat(send, chat == null ? new ArrayList<>() : new ArrayList<>(chat.keys)));
        Map<Long, AccountKeys> nextAccounts = new HashMap<>(accounts);
        nextAccounts.put(ownerUid, new AccountKeys(nextChats, ak.pruned, ak.plainTopics, ak.readOnly));
        publish(nextAccounts);
    }

    /** The lock button: encrypt (plain = false) or not what this device sends to one topic. */
    public static synchronized void setTopicPlain(int account, long dialogId, long topicId, boolean plain) {
        setTopicPlain(uidOf(account), dialogId, topicId, plain);
    }

    public static synchronized void setTopicPlain(long ownerUid, long dialogId, long topicId, boolean plain) {
        if (ownerUid == 0) {
            return;
        }
        ensureLoaded();
        AccountKeys ak = accounts.get(ownerUid);
        if (ak == null) {
            ak = EMPTY_ACCOUNT;
        }
        Map<Long, Set<Long>> nextPlain = new HashMap<>(ak.plainTopics);
        Set<Long> topics = new HashSet<>();
        if (nextPlain.containsKey(dialogId)) {
            topics.addAll(nextPlain.get(dialogId));
        }
        if (plain) {
            topics.add(topicId);
        } else {
            topics.remove(topicId);
        }
        if (topics.isEmpty()) {
            nextPlain.remove(dialogId);
        } else {
            nextPlain.put(dialogId, Collections.unmodifiableSet(topics));
        }
        Map<Long, Chat> nextChats = ak.chats;
        Chat chat = ak.chats.get(dialogId);
        if (!plain && chat != null && !chat.send) {
            // Sending used to be off for the whole chat (older versions): the lock turns it back on.
            nextChats = new HashMap<>(ak.chats);
            nextChats.put(dialogId, new Chat(true, new ArrayList<>(chat.keys)));
        }
        Map<Long, AccountKeys> nextAccounts = new HashMap<>(accounts);
        AccountKeys updated = new AccountKeys(nextChats, ak.pruned, nextPlain, ak.readOnly);
        if (updated.isEmpty()) {
            nextAccounts.remove(ownerUid);
        } else {
            nextAccounts.put(ownerUid, updated);
        }
        publish(nextAccounts);
    }

    public static synchronized void removeAll(long ownerUid, long dialogId) {
        if (ownerUid == 0) {
            return;
        }
        ensureLoaded();
        Map<Long, JSONArray> stuck = unreadable.get(ownerUid);
        if (stuck != null && stuck.remove(dialogId) != null) {
            save(accounts);
        }
        AccountKeys ak = accounts.get(ownerUid);
        if (ak == null) {
            return;
        }
        boolean changed = false;
        Map<Long, Chat> nextChats = ak.chats;
        if (ak.chats.containsKey(dialogId)) {
            nextChats = new HashMap<>(ak.chats);
            nextChats.remove(dialogId);
            changed = true;
        }
        Map<Long, Set<Long>> nextPlain = ak.plainTopics;
        if (ak.plainTopics.containsKey(dialogId)) {
            nextPlain = new HashMap<>(ak.plainTopics);
            nextPlain.remove(dialogId);
            changed = true;
        }
        if (!changed) {
            return;
        }
        Map<Long, AccountKeys> nextAccounts = new HashMap<>(accounts);
        Set<Integer> nextRo = ak.readOnly;
        Chat removedChat = ak.chats.get(dialogId);
        if (removedChat != null && !ak.readOnly.isEmpty()) {
            nextRo = new HashSet<>(ak.readOnly);
            for (Key k : removedChat.keys) {
                nextRo.remove(k.keyId);
            }
        }
        AccountKeys updated = new AccountKeys(nextChats, ak.pruned, nextPlain, nextRo);
        if (updated.isEmpty()) {
            nextAccounts.remove(ownerUid);
        } else {
            nextAccounts.put(ownerUid, updated);
        }
        publish(nextAccounts);
    }

    /** Clears all stored keys, pruned ids and per-topic switches for ONE account only. */
    static synchronized void forgetAccount(long ownerUid) {
        if (ownerUid == 0) {
            return;
        }
        ensureLoaded();
        if (unreadable.remove(ownerUid) != null) {
            save(accounts);
        }
        if (!accounts.containsKey(ownerUid)) {
            return;
        }
        Map<Long, AccountKeys> nextAccounts = new HashMap<>(accounts);
        nextAccounts.remove(ownerUid);
        publish(nextAccounts);
    }

    /** Clears all stored keys, pruned ids and per-topic switches across all accounts. */
    static synchronized void forgetAll() {
        ensureLoaded();
        unreadable.clear();
        accounts = Collections.emptyMap();
        anyKeys = false;
        try {
            prefs().edit()
                    .remove(PREFS_V2)
                    .remove(PREFS_CHATS)
                    .remove(PREFS_PRUNED)
                    .remove(PREFS_PLAIN_TOPICS)
                    .commit();
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    static byte[] parseExport(String text) {
        if (text == null) {
            return null;
        }
        String t = text.replaceAll("\\s+", "");
        int at = t.indexOf(EXPORT_PREFIX);
        if (at < 0) {
            return null;
        }
        t = t.substring(at + EXPORT_PREFIX.length());
        int end = 0;
        while (end < t.length() && isBase64Url(t.charAt(end))) {
            end++;
        }
        try {
            byte[] secret = Base64.decode(t.substring(0, end), Base64.URL_SAFE | Base64.NO_PADDING | Base64.NO_WRAP);
            return secret.length == SpiderCrypto.KEY_BYTES ? secret : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static boolean isBase64Url(char c) {
        return c >= 'A' && c <= 'Z' || c >= 'a' && c <= 'z' || c >= '0' && c <= '9' || c == '-' || c == '_';
    }

    private static int compareKeys(Key a, Key b) {
        int c = Long.compare(b.created, a.created);
        return c != 0 ? c : Integer.compare(b.keyId, a.keyId);
    }

    private static void addKey(long ownerUid, long dialogId, Key key, boolean enableSending) {
        ensureLoaded();
        AccountKeys ak = accounts.get(ownerUid);
        if (ak == null) {
            ak = EMPTY_ACCOUNT;
        }
        Chat chat = ak.chats.get(dialogId);
        List<Key> list = new ArrayList<>();
        list.add(key);
        if (chat != null) {
            for (Key k : chat.keys) {
                if (k.keyId != key.keyId) {
                    list.add(k);
                }
            }
        }
        Collections.sort(list, SpiderKeys::compareKeys);
        Map<Long, Chat> nextChats = new HashMap<>(ak.chats);
        nextChats.put(dialogId, new Chat(enableSending || chat == null || chat.send, list));
        Map<Long, AccountKeys> nextAccounts = new HashMap<>(accounts);
        nextAccounts.put(ownerUid, new AccountKeys(nextChats, ak.pruned, ak.plainTopics, ak.readOnly));
        publish(nextAccounts);
        SpiderLater.onNewKey(ownerUid, dialogId);
    }

    private static void publish(Map<Long, AccountKeys> next) {
        boolean any = false;
        for (AccountKeys ak : next.values()) {
            if (!ak.byId.isEmpty()) {
                any = true;
                break;
            }
        }
        accounts = Collections.unmodifiableMap(next);
        anyKeys = any;
        save(next);
    }

    // ---- persistence ----------------------------------------------------------------------------

    private static void ensureLoaded() {
        if (loaded) {
            return;
        }
        synchronized (SpiderKeys.class) {
            if (loaded || ApplicationLoader.applicationContext == null) {
                return;
            }
            Map<Long, AccountKeys> map = new HashMap<>();
            boolean migrated = false;
            try {
                SharedPreferences sp = prefs();
                String v2 = sp.getString(PREFS_V2, null);
                if (v2 != null) {
                    JSONObject root = new JSONObject(v2);
                    for (Iterator<String> it = root.keys(); it.hasNext(); ) {
                        String uidStr = it.next();
                        long ownerUid = Long.parseLong(uidStr);
                        if (ownerUid == 0) {
                            continue;
                        }
                        JSONObject accObj = root.getJSONObject(uidStr);
                        Map<Long, Chat> chats = readChats(ownerUid, accObj.optJSONObject("chats"));
                        Set<Integer> pruned = readPruned(accObj.optJSONArray("pruned"));
                        Map<Long, Set<Long>> plain = readPlainTopics(accObj.optJSONObject("plainTopics"));
                        Set<Integer> readOnly = readPruned(accObj.optJSONArray("readOnly"));
                        AccountKeys ak = new AccountKeys(chats, pruned, plain, readOnly);
                        if (!ak.isEmpty()) {
                            map.put(ownerUid, ak);
                        }
                    }
                } else if (sp.contains(PREFS_CHATS) || sp.contains(PREFS_PRUNED) || sp.contains(PREFS_PLAIN_TOPICS)) {
                    migrated = migrateLegacy(sp, map);
                }
            } catch (Exception e) {
                FileLog.e(e);
            }
            boolean any = false;
            for (AccountKeys ak : map.values()) {
                if (!ak.byId.isEmpty()) {
                    any = true;
                    break;
                }
            }
            accounts = Collections.unmodifiableMap(map);
            anyKeys = any;
            unreadableTriedAt = System.currentTimeMillis();
            loaded = true;
            if (migrated) {
                save(map);
                try {
                    prefs().edit()
                            .remove(PREFS_CHATS)
                            .remove(PREFS_PRUNED)
                            .remove(PREFS_PLAIN_TOPICS)
                            .commit();
                } catch (Exception e) {
                    FileLog.e(e);
                }
            }
            pruneLocked();
        }
    }

    private static boolean migrateLegacy(SharedPreferences sp, Map<Long, AccountKeys> out) {
        Map<Long, Map<Long, Chat>> chatsByUid = new HashMap<>();
        Map<Long, Map<Long, Set<Long>>> plainByUid = new HashMap<>();
        Set<Integer> legacyPruned = new LinkedHashSet<>();
        try {
            String json = sp.getString(PREFS_CHATS, null);
            if (json != null) {
                JSONObject root = new JSONObject(json);
                for (Iterator<String> it = root.keys(); it.hasNext(); ) {
                    String dialog = it.next();
                    long dialogId = Long.parseLong(dialog);
                    long ownerUid = legacyOwnerOf(dialogId);
                    if (ownerUid == 0) {
                        continue;
                    }
                    JSONObject entry = root.getJSONObject(dialog);
                    Chat chat = readOneChat(ownerUid, dialogId, entry);
                    if (chat != null) {
                        Map<Long, Chat> m = chatsByUid.get(ownerUid);
                        if (m == null) {
                            chatsByUid.put(ownerUid, m = new HashMap<>());
                        }
                        m.put(dialogId, chat);
                    }
                }
            }
            String prunedJson = sp.getString(PREFS_PRUNED, null);
            if (prunedJson != null) {
                legacyPruned = readPruned(new JSONArray(prunedJson));
            }
            String plainJson = sp.getString(PREFS_PLAIN_TOPICS, null);
            if (plainJson != null) {
                JSONObject root = new JSONObject(plainJson);
                for (Iterator<String> it = root.keys(); it.hasNext(); ) {
                    String dialog = it.next();
                    long dialogId = Long.parseLong(dialog);
                    long ownerUid = legacyOwnerOf(dialogId);
                    if (ownerUid == 0) {
                        continue;
                    }
                    JSONArray array = root.getJSONArray(dialog);
                    Set<Long> topics = new HashSet<>();
                    for (int i = 0; i < array.length(); i++) {
                        topics.add(array.getLong(i));
                    }
                    if (!topics.isEmpty()) {
                        Map<Long, Set<Long>> pm = plainByUid.get(ownerUid);
                        if (pm == null) {
                            plainByUid.put(ownerUid, pm = new HashMap<>());
                        }
                        pm.put(dialogId, Collections.unmodifiableSet(topics));
                    }
                }
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
        Set<Long> uids = new HashSet<>();
        uids.addAll(chatsByUid.keySet());
        uids.addAll(plainByUid.keySet());
        if (uids.isEmpty() && !legacyPruned.isEmpty()) {
            long def = defaultOwnerUid();
            if (def != 0) {
                uids.add(def);
            }
        }
        for (long uid : uids) {
            Map<Long, Chat> cm = chatsByUid.containsKey(uid) ? chatsByUid.get(uid) : Collections.<Long, Chat>emptyMap();
            Map<Long, Set<Long>> pm = plainByUid.containsKey(uid) ? plainByUid.get(uid) : Collections.<Long, Set<Long>>emptyMap();
            AccountKeys ak = new AccountKeys(cm, new LinkedHashSet<>(legacyPruned), pm);
            if (!ak.isEmpty()) {
                out.put(uid, ak);
            }
        }
        return !uids.isEmpty() || defaultOwnerUid() != 0;
    }

    private static Map<Long, Chat> readChats(long ownerUid, JSONObject root) throws Exception {
        Map<Long, Chat> map = new HashMap<>();
        if (root == null) {
            return map;
        }
        for (Iterator<String> it = root.keys(); it.hasNext(); ) {
            String dialog = it.next();
            long dialogId = Long.parseLong(dialog);
            Chat chat = readOneChat(ownerUid, dialogId, root.getJSONObject(dialog));
            if (chat != null) {
                map.put(dialogId, chat);
            }
        }
        return map;
    }

    private static Chat readOneChat(long ownerUid, long dialogId, JSONObject entry) throws Exception {
        JSONArray array = entry.getJSONArray("keys");
        List<Key> keys = new ArrayList<>();
        for (int i = 0; i < array.length(); i++) {
            Object item = array.get(i);
            String stored = item instanceof JSONObject ? ((JSONObject) item).getString("k") : String.valueOf(item);
            long created = item instanceof JSONObject ? ((JSONObject) item).optLong("t", 0) : 0;
            boolean[] lost = new boolean[1];
            byte[] secret = unwrap(stored, lost);
            if (secret != null && secret.length == SpiderCrypto.KEY_BYTES) {
                keys.add(new Key(ownerUid, dialogId, secret, created, stored));
            } else if (secret == null && !lost[0]) {
                Map<Long, JSONArray> chats = unreadable.get(ownerUid);
                if (chats == null) {
                    unreadable.put(ownerUid, chats = new HashMap<>());
                }
                JSONArray items = chats.get(dialogId);
                if (items == null) {
                    chats.put(dialogId, items = new JSONArray());
                }
                items.put(item);
            }
        }
        Collections.sort(keys, SpiderKeys::compareKeys);
        boolean send = entry.optBoolean("send", true);
        return keys.isEmpty() && send ? null : new Chat(send, keys);
    }

    /** True if the Keystore could not open some keys and it is time to try again. */
    static synchronized boolean mayRetryUnreadable() {
        return !unreadable.isEmpty() && Math.abs(System.currentTimeMillis() - unreadableTriedAt) >= UNREADABLE_RETRY_MS;
    }

    /** Tries once more what the Keystore could not open; true if some keys are back. Takes a while (background thread). */
    static synchronized boolean retryUnreadable() {
        if (!mayRetryUnreadable()) {
            return false;
        }
        unreadableTriedAt = System.currentTimeMillis();
        List<Key> back = new ArrayList<>();
        boolean changed = false;
        boolean down = false; // still does not answer: no use in asking about the rest
        for (Iterator<Map.Entry<Long, Map<Long, JSONArray>>> a = unreadable.entrySet().iterator(); a.hasNext(); ) {
            Map.Entry<Long, Map<Long, JSONArray>> account = a.next();
            for (Iterator<Map.Entry<Long, JSONArray>> c = account.getValue().entrySet().iterator(); c.hasNext(); ) {
                Map.Entry<Long, JSONArray> chat = c.next();
                JSONArray left = new JSONArray();
                for (int i = 0; i < chat.getValue().length(); i++) {
                    Object item = chat.getValue().opt(i);
                    String stored = item instanceof JSONObject ? ((JSONObject) item).optString("k") : String.valueOf(item);
                    boolean[] lost = new boolean[1];
                    byte[] secret = down ? null : unwrap(stored, lost);
                    if (secret != null && secret.length == SpiderCrypto.KEY_BYTES) {
                        back.add(new Key(account.getKey(), chat.getKey(), secret, item instanceof JSONObject ? ((JSONObject) item).optLong("t", 0) : 0, stored));
                        changed = true;
                    } else if (secret != null || lost[0]) {
                        changed = true;
                    } else {
                        down = true;
                        left.put(item);
                    }
                }
                if (left.length() == 0) {
                    c.remove();
                } else {
                    chat.setValue(left);
                }
            }
            if (account.getValue().isEmpty()) {
                a.remove();
            }
        }
        for (Key k : back) {
            addKey(k.ownerUid, k.dialogId, k, false);
        }
        if (changed && back.isEmpty()) {
            save(accounts);
        }
        return !back.isEmpty();
    }

    private static Set<Integer> readPruned(JSONArray array) throws Exception {
        LinkedHashSet<Integer> gone = new LinkedHashSet<>();
        if (array != null) {
            for (int i = 0; i < array.length(); i++) {
                gone.add(array.getInt(i));
            }
        }
        return gone;
    }

    private static Map<Long, Set<Long>> readPlainTopics(JSONObject root) throws Exception {
        Map<Long, Set<Long>> plain = new HashMap<>();
        if (root == null) {
            return plain;
        }
        for (Iterator<String> it = root.keys(); it.hasNext(); ) {
            String dialog = it.next();
            JSONArray array = root.getJSONArray(dialog);
            Set<Long> topics = new HashSet<>();
            for (int i = 0; i < array.length(); i++) {
                topics.add(array.getLong(i));
            }
            if (!topics.isEmpty()) {
                plain.put(Long.parseLong(dialog), Collections.unmodifiableSet(topics));
            }
        }
        return plain;
    }

    private static void save(Map<Long, AccountKeys> map) {
        try {
            JSONObject root = new JSONObject();
            for (Map.Entry<Long, AccountKeys> ae : map.entrySet()) {
                AccountKeys ak = ae.getValue();
                if (ak.isEmpty()) {
                    continue;
                }
                JSONObject accObj = new JSONObject();
                JSONObject chatsObj = new JSONObject();
                for (Map.Entry<Long, Chat> e : ak.chats.entrySet()) {
                    JSONArray keys = new JSONArray();
                    for (Key k : e.getValue().keys) {
                        JSONObject item = new JSONObject();
                        item.put("k", k.stored());
                        item.put("t", k.created);
                        keys.put(item);
                    }
                    JSONObject entry = new JSONObject();
                    entry.put("send", e.getValue().send);
                    entry.put("keys", keys);
                    chatsObj.put(Long.toString(e.getKey()), entry);
                }
                accObj.put("chats", chatsObj);
                if (!ak.pruned.isEmpty()) {
                    accObj.put("pruned", new JSONArray(ak.pruned));
                }
                if (!ak.readOnly.isEmpty()) {
                    accObj.put("readOnly", new JSONArray(ak.readOnly));
                }
                if (!ak.plainTopics.isEmpty()) {
                    JSONObject plainObj = new JSONObject();
                    for (Map.Entry<Long, Set<Long>> e : ak.plainTopics.entrySet()) {
                        plainObj.put(Long.toString(e.getKey()), new JSONArray(e.getValue()));
                    }
                    accObj.put("plainTopics", plainObj);
                }
                root.put(Long.toString(ae.getKey()), accObj);
            }
            for (Map.Entry<Long, Map<Long, JSONArray>> ue : unreadable.entrySet()) {
                putUnreadable(root, ue.getKey(), ue.getValue());
            }
            prefs().edit().putString(PREFS_V2, root.toString()).commit();
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    /** Items the Keystore could not open go back into the storage as they came from it. */
    private static void putUnreadable(JSONObject root, long ownerUid, Map<Long, JSONArray> chats) throws Exception {
        JSONObject accObj = root.optJSONObject(Long.toString(ownerUid));
        if (accObj == null) {
            root.put(Long.toString(ownerUid), accObj = new JSONObject());
        }
        JSONObject chatsObj = accObj.optJSONObject("chats");
        if (chatsObj == null) {
            accObj.put("chats", chatsObj = new JSONObject());
        }
        for (Map.Entry<Long, JSONArray> e : chats.entrySet()) {
            JSONObject entry = chatsObj.optJSONObject(Long.toString(e.getKey()));
            if (entry == null) {
                chatsObj.put(Long.toString(e.getKey()), entry = new JSONObject().put("send", true).put("keys", new JSONArray()));
            }
            JSONArray keys = entry.getJSONArray("keys");
            for (int i = 0; i < e.getValue().length(); i++) {
                keys.put(e.getValue().get(i));
            }
        }
    }

    static SharedPreferences prefs() {
        return ApplicationLoader.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static SecretKey wrapKey() throws Exception {
        KeyStore ks = KeyStore.getInstance(KEYSTORE);
        ks.load(null);
        KeyStore.Entry entry = ks.getEntry(WRAP_ALIAS, null);
        if (entry instanceof KeyStore.SecretKeyEntry) {
            return ((KeyStore.SecretKeyEntry) entry).getSecretKey();
        }
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE);
        generator.init(new KeyGenParameterSpec.Builder(WRAP_ALIAS, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build());
        return generator.generateKey();
    }

    static String wrap(byte[] secret) {
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, wrapKey());
            byte[] iv = cipher.getIV();
            byte[] ct = cipher.doFinal(secret);
            byte[] out = new byte[1 + iv.length + ct.length];
            out[0] = (byte) iv.length;
            System.arraycopy(iv, 0, out, 1, iv.length);
            System.arraycopy(ct, 0, out, 1 + iv.length, ct.length);
            return WRAPPED + Base64.encodeToString(out, Base64.NO_WRAP);
        } catch (Exception e) {
            // Keystore broken on this device: keep the key usable rather than lose the chat.
            FileLog.e(e);
            return PLAIN + Base64.encodeToString(secret, Base64.NO_WRAP);
        }
    }

    /** Null if it cannot be read; {@code lost[0]} then tells whether trying again later makes no sense. */
    static byte[] unwrap(String stored, boolean[] lost) {
        try {
            if (stored.startsWith(PLAIN)) {
                return Base64.decode(stored.substring(PLAIN.length()), Base64.NO_WRAP);
            }
            if (!stored.startsWith(WRAPPED)) {
                lost[0] = true;
                return null;
            }
            byte[] in = Base64.decode(stored.substring(WRAPPED.length()), Base64.NO_WRAP);
            int ivLength = in[0] & 0xff;
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, wrapKey(), new GCMParameterSpec(128, in, 1, ivLength));
            return cipher.doFinal(in, 1 + ivLength, in.length - 1 - ivLength);
        } catch (AEADBadTagException | IllegalArgumentException | IndexOutOfBoundsException e) {
            FileLog.e(e);
            lost[0] = true; // damaged, or wrapped with a key this phone does not have any more
            return null;
        } catch (Exception e) {
            FileLog.e(e);
            return null;
        }
    }
}
