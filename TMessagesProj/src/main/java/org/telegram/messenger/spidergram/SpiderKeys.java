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

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * Group keys, one or more per chat. The newest key of a chat encrypts what is sent, every key of
 * the chat decrypts. Keys live in app-private preferences, wrapped by an AES key that never leaves
 * the Android Keystore. Reads are lock-free (copy-on-write snapshots), because the message
 * deserializer asks for keys on network and storage threads.
 */
public final class SpiderKeys {

    public static final String EXPORT_PREFIX = "spidergram1:";

    private static final String PREFS = "spidergram";
    private static final String PREFS_CHATS = "chats";
    private static final String KEYSTORE = "AndroidKeyStore";
    private static final String WRAP_ALIAS = "spidergram-wrap";
    private static final String WRAPPED = "k1:";
    private static final String PLAIN = "p1:";
    private static final String PREFS_PRUNED = "pruned";
    /** Forum topics (or whole chats, topic 0) where this device sends without encryption: {"dialogId": [topicId, ...]}. */
    private static final String PREFS_PLAIN_TOPICS = "plainTopics";

    /**
     * Keys older than this are deleted (each chat's newest key is always kept). Messages already
     * decrypted stay readable from the app's local cache; the copies on Telegram's servers become
     * unreadable for good, even to someone who steals the keys later.
     */
    public static final long KEEP_SECONDS = 90L * 24 * 3600;
    private static final int MAX_PRUNED_IDS = 2000;

    public static final class Key {
        public final long dialogId;
        public final int keyId;
        /** Unix time the key was created; the newest key of a chat is the one used for sending. */
        public final long created;
        final byte[] secret;
        final byte[] aeadKey;

        Key(long dialogId, byte[] secret, long created) {
            this.dialogId = dialogId;
            this.secret = secret;
            this.created = created;
            this.keyId = ByteBuffer.wrap(SpiderCrypto.hkdf(secret, null, label("key-id"), 4)).getInt();
            this.aeadKey = SpiderCrypto.hkdf(secret, null, label("aead"), SpiderCrypto.KEY_BYTES);
        }
    }

    private static final class Chat {
        final boolean send;
        final List<Key> keys; // newest first

        Chat(boolean send, List<Key> keys) {
            this.send = send;
            this.keys = Collections.unmodifiableList(keys);
        }
    }

    private static volatile boolean loaded;
    private static volatile Map<Long, Chat> chats = Collections.emptyMap();
    private static volatile Map<Integer, Key> byId = Collections.emptyMap();
    /** Ids of keys deleted by age, so their messages are labelled instead of asked for again. */
    private static volatile Set<Integer> pruned = Collections.emptySet();
    /** Topics switched to plain sending with the lock button; every other topic is encrypted. */
    private static volatile Map<Long, Set<Long>> plainTopics = Collections.emptyMap();

    private SpiderKeys() {
    }

    private static byte[] label(String name) {
        return ("spidergram/1/" + name).getBytes(StandardCharsets.US_ASCII);
    }

    // ---- reads (any thread) ---------------------------------------------------------------------

    public static boolean hasAny() {
        ensureLoaded();
        return !byId.isEmpty();
    }

    public static Key byId(int keyId) {
        ensureLoaded();
        return byId.get(keyId);
    }

    public static boolean hasKeys(long dialogId) {
        ensureLoaded();
        Chat chat = chats.get(dialogId);
        return chat != null && !chat.keys.isEmpty();
    }

    public static boolean isSendEnabled(long dialogId) {
        ensureLoaded();
        Chat chat = chats.get(dialogId);
        return chat != null && chat.send && !chat.keys.isEmpty();
    }

    /** The key outgoing messages of this chat are encrypted with, or null if sending is plain. */
    public static Key currentForSending(long dialogId) {
        if (dialogId == 0) {
            return null;
        }
        ensureLoaded();
        Chat chat = chats.get(dialogId);
        return chat != null && chat.send && !chat.keys.isEmpty() ? chat.keys.get(0) : null;
    }

    /** The sending key for one forum topic (0 = a chat without topics), or null if that topic sends plain. */
    public static Key currentForSending(long dialogId, long topicId) {
        Key key = currentForSending(dialogId);
        return key != null && !isTopicPlain(dialogId, topicId) ? key : null;
    }

    public static boolean isTopicPlain(long dialogId, long topicId) {
        ensureLoaded();
        Set<Long> topics = plainTopics.get(dialogId);
        return topics != null && topics.contains(topicId);
    }

    /** True if some topic of this chat was switched to plain sending. */
    public static boolean hasPlainTopics(long dialogId) {
        ensureLoaded();
        Set<Long> topics = plainTopics.get(dialogId);
        return topics != null && !topics.isEmpty();
    }

    public static List<Key> keys(long dialogId) {
        ensureLoaded();
        Chat chat = chats.get(dialogId);
        return chat == null ? Collections.<Key>emptyList() : chat.keys;
    }

    /** Chats that have at least one key (the backup channel polls their mailboxes). */
    static List<Long> dialogsWithKeys() {
        ensureLoaded();
        List<Long> out = new ArrayList<>();
        for (Map.Entry<Long, Chat> e : chats.entrySet()) {
            if (!e.getValue().keys.isEmpty()) {
                out.add(e.getKey());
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

    // ---- writes (UI thread) ---------------------------------------------------------------------

    public static synchronized Key generate(long dialogId) {
        Key key = new Key(dialogId, SpiderCrypto.randomBytes(SpiderCrypto.KEY_BYTES), now());
        addKey(dialogId, key, true);
        return key;
    }

    /**
     * Adds a key that arrived through the automatic exchange. Keys are ordered by creation time,
     * so a newer key becomes the sending key and an older one is kept only for reading.
     * Returns null if the key belongs to another chat or was already deleted by age.
     */
    static synchronized Key addEpoch(long dialogId, byte[] secret, long created) {
        ensureLoaded();
        Key key = new Key(dialogId, secret, created);
        if (pruned.contains(key.keyId)) {
            return null; // deleted on purpose: someone sending it again must not bring it back
        }
        Key existing = byId.get(key.keyId);
        if (existing != null) {
            return existing.dialogId == dialogId ? existing : null;
        }
        addKey(dialogId, key, false);
        pruneLocked();
        return key;
    }

    public static long now() {
        return System.currentTimeMillis() / 1000;
    }

    /** True if a key with this id was deleted because of its age. */
    public static boolean wasPruned(int keyId) {
        ensureLoaded();
        return pruned.contains(keyId);
    }

    /** Deletes keys older than {@link #KEEP_SECONDS}, except the newest key of each chat. */
    public static synchronized int prune() {
        ensureLoaded();
        return pruneLocked();
    }

    /** Caller holds the class lock. */
    private static int pruneLocked() {
        long cutoff = now() - KEEP_SECONDS;
        Map<Long, Chat> next = null;
        List<Integer> gone = new ArrayList<>();
        for (Map.Entry<Long, Chat> e : chats.entrySet()) {
            Chat chat = e.getValue();
            List<Key> kept = new ArrayList<>();
            for (int i = 0; i < chat.keys.size(); i++) {
                Key k = chat.keys.get(i);
                if (i > 0 && k.created > 0 && k.created < cutoff) {
                    gone.add(k.keyId);
                } else {
                    kept.add(k);
                }
            }
            if (kept.size() != chat.keys.size()) {
                if (next == null) {
                    next = new HashMap<>(chats);
                }
                next.put(e.getKey(), new Chat(chat.send, kept));
            }
        }
        if (next == null) {
            return 0;
        }
        LinkedHashSet<Integer> ids = new LinkedHashSet<>(pruned);
        ids.addAll(gone);
        Iterator<Integer> it = ids.iterator();
        while (ids.size() > MAX_PRUNED_IDS && it.hasNext()) {
            it.next();
            it.remove();
        }
        pruned = Collections.unmodifiableSet(ids);
        try {
            prefs().edit().putString(PREFS_PRUNED, new JSONArray(ids).toString()).commit();
        } catch (Exception ex) {
            FileLog.e(ex);
        }
        publish(next);
        return gone.size();
    }

    /** Adds a key received from a friend; it becomes the key used for sending. */
    public static synchronized Key importKey(long dialogId, String text) {
        byte[] secret = parseExport(text);
        if (secret == null) {
            throw new IllegalArgumentException("format");
        }
        Key key = new Key(dialogId, secret, now());
        Key existing = byId.get(key.keyId);
        if (existing != null && existing.dialogId != dialogId) {
            throw new IllegalStateException("other_chat");
        }
        if (existing != null) {
            return existing;
        }
        addKey(dialogId, key, true);
        return key;
    }

    public static synchronized void setSendEnabled(long dialogId, boolean send) {
        ensureLoaded();
        Chat chat = chats.get(dialogId);
        if (chat == null) {
            return;
        }
        Map<Long, Chat> next = new HashMap<>(chats);
        next.put(dialogId, new Chat(send, new ArrayList<>(chat.keys)));
        publish(next);
    }

    /** The lock button: encrypt (plain = false) or not what this device sends to one topic. */
    public static synchronized void setTopicPlain(long dialogId, long topicId, boolean plain) {
        ensureLoaded();
        Map<Long, Set<Long>> next = new HashMap<>(plainTopics);
        Set<Long> topics = new java.util.HashSet<>();
        if (next.containsKey(dialogId)) {
            topics.addAll(next.get(dialogId));
        }
        if (plain) {
            topics.add(topicId);
        } else {
            topics.remove(topicId);
        }
        if (topics.isEmpty()) {
            next.remove(dialogId);
        } else {
            next.put(dialogId, Collections.unmodifiableSet(topics));
        }
        plainTopics = Collections.unmodifiableMap(next);
        savePlainTopics(next);
        Chat chat = chats.get(dialogId);
        if (!plain && chat != null && !chat.send) {
            // Sending used to be off for the whole chat (older versions): the lock turns it back on.
            setSendEnabled(dialogId, true);
        }
    }

    public static synchronized void removeAll(long dialogId) {
        ensureLoaded();
        if (plainTopics.containsKey(dialogId)) {
            Map<Long, Set<Long>> topics = new HashMap<>(plainTopics);
            topics.remove(dialogId);
            plainTopics = Collections.unmodifiableMap(topics);
            savePlainTopics(topics);
        }
        if (!chats.containsKey(dialogId)) {
            return;
        }
        Map<Long, Chat> next = new HashMap<>(chats);
        next.remove(dialogId);
        publish(next);
    }

    /** Clears all stored keys, pruned ids and per-topic switches (when no accounts remain). */
    static synchronized void forgetAll() {
        ensureLoaded();
        chats = Collections.emptyMap();
        byId = Collections.emptyMap();
        pruned = Collections.emptySet();
        plainTopics = Collections.emptyMap();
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

    private static void addKey(long dialogId, Key key, boolean enableSending) {
        ensureLoaded();
        Chat chat = chats.get(dialogId);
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
        Map<Long, Chat> next = new HashMap<>(chats);
        next.put(dialogId, new Chat(enableSending || chat == null || chat.send, list));
        publish(next);
    }

    private static void publish(Map<Long, Chat> next) {
        Map<Integer, Key> ids = new HashMap<>();
        for (Chat chat : next.values()) {
            for (Key k : chat.keys) {
                ids.put(k.keyId, k);
            }
        }
        chats = Collections.unmodifiableMap(next);
        byId = Collections.unmodifiableMap(ids);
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
            Map<Long, Chat> map = new HashMap<>();
            Map<Integer, Key> ids = new HashMap<>();
            try {
                String json = prefs().getString(PREFS_CHATS, null);
                if (json != null) {
                    JSONObject root = new JSONObject(json);
                    Iterator<String> it = root.keys();
                    while (it.hasNext()) {
                        String dialog = it.next();
                        long dialogId = Long.parseLong(dialog);
                        JSONObject entry = root.getJSONObject(dialog);
                        JSONArray array = entry.getJSONArray("keys");
                        List<Key> keys = new ArrayList<>();
                        for (int i = 0; i < array.length(); i++) {
                            Object item = array.get(i);
                            String stored = item instanceof JSONObject ? ((JSONObject) item).getString("k") : String.valueOf(item);
                            long created = item instanceof JSONObject ? ((JSONObject) item).optLong("t", 0) : 0;
                            byte[] secret = unwrap(stored);
                            if (secret != null && secret.length == SpiderCrypto.KEY_BYTES) {
                                Key k = new Key(dialogId, secret, created);
                                keys.add(k);
                                ids.put(k.keyId, k);
                            }
                        }
                        Collections.sort(keys, SpiderKeys::compareKeys);
                        if (!keys.isEmpty()) {
                            map.put(dialogId, new Chat(entry.optBoolean("send", true), keys));
                        }
                    }
                }
            } catch (Exception e) {
                FileLog.e(e);
            }
            LinkedHashSet<Integer> gone = new LinkedHashSet<>();
            try {
                JSONArray array = new JSONArray(prefs().getString(PREFS_PRUNED, "[]"));
                for (int i = 0; i < array.length(); i++) {
                    gone.add(array.getInt(i));
                }
            } catch (Exception e) {
                FileLog.e(e);
            }
            Map<Long, Set<Long>> plain = new HashMap<>();
            try {
                JSONObject root = new JSONObject(prefs().getString(PREFS_PLAIN_TOPICS, "{}"));
                for (Iterator<String> it = root.keys(); it.hasNext(); ) {
                    String dialog = it.next();
                    JSONArray array = root.getJSONArray(dialog);
                    Set<Long> topics = new java.util.HashSet<>();
                    for (int i = 0; i < array.length(); i++) {
                        topics.add(array.getLong(i));
                    }
                    if (!topics.isEmpty()) {
                        plain.put(Long.parseLong(dialog), Collections.unmodifiableSet(topics));
                    }
                }
            } catch (Exception e) {
                FileLog.e(e);
            }
            chats = Collections.unmodifiableMap(map);
            byId = Collections.unmodifiableMap(ids);
            pruned = Collections.unmodifiableSet(gone);
            plainTopics = Collections.unmodifiableMap(plain);
            loaded = true;
            pruneLocked();
        }
    }

    private static void save(Map<Long, Chat> map) {
        try {
            JSONObject root = new JSONObject();
            for (Map.Entry<Long, Chat> e : map.entrySet()) {
                JSONArray keys = new JSONArray();
                for (Key k : e.getValue().keys) {
                    JSONObject item = new JSONObject();
                    item.put("k", wrap(k.secret));
                    item.put("t", k.created);
                    keys.put(item);
                }
                JSONObject entry = new JSONObject();
                entry.put("send", e.getValue().send);
                entry.put("keys", keys);
                root.put(Long.toString(e.getKey()), entry);
            }
            prefs().edit().putString(PREFS_CHATS, root.toString()).commit();
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    private static void savePlainTopics(Map<Long, Set<Long>> map) {
        try {
            JSONObject root = new JSONObject();
            for (Map.Entry<Long, Set<Long>> e : map.entrySet()) {
                root.put(Long.toString(e.getKey()), new JSONArray(e.getValue()));
            }
            prefs().edit().putString(PREFS_PLAIN_TOPICS, root.toString()).apply();
        } catch (Exception e) {
            FileLog.e(e);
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

    static byte[] unwrap(String stored) {
        try {
            if (stored.startsWith(PLAIN)) {
                return Base64.decode(stored.substring(PLAIN.length()), Base64.NO_WRAP);
            }
            if (!stored.startsWith(WRAPPED)) {
                return null;
            }
            byte[] in = Base64.decode(stored.substring(WRAPPED.length()), Base64.NO_WRAP);
            int ivLength = in[0] & 0xff;
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, wrapKey(), new GCMParameterSpec(128, in, 1, ivLength));
            return cipher.doFinal(in, 1 + ivLength, in.length - 1 - ivLength);
        } catch (Exception e) {
            FileLog.e(e);
            return null;
        }
    }
}
