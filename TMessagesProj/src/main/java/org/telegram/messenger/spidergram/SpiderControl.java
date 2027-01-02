/*
 * Spidergram: end-to-end encryption for chosen Telegram group chats.
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;

/**
 * Key-exchange messages. Pure Java (testable on a desktop JVM). Both kinds are posted in the group
 * itself, signed with the device's Ed25519 identity key.
 *
 * <pre>
 * ANNOUNCE = 0x02 0x01 chatId(8) userId(8) deviceId(8) created(8) ed25519(32) x25519(32) mlkem768(1184) sig(64)
 *            "here is my device; send me the group key"
 * KEYS     = 0x02 0x02 chatId(8) userId(8) deviceId(8) ed25519(32) x25519(32) mlkem768(1184)
 *            epochCreated(8) epochKeyId(4) ephX25519(32) count(1)
 *            count * { userId(8) deviceId(8) mlkemCt(1088) wrapped(48) } sig(64)
 *            "the group key, wrapped for each of these devices" (carries the sender's full public
 *            bundle, so a newcomer can answer without having seen the sender's ANNOUNCE)
 * VOUCH    = 0x02 0x03 chatId(8) userId(8) deviceId(8) ed25519(32) verdict(1)
 *            targetUserId(8) targetDeviceId(8) targetBundleHash(32) created(8) sig(64)
 *            "I approve (1) / reject (2) this device", a person's decision, see SpiderTrust
 * </pre>
 *
 * Wrapping is a hybrid KEM, in the spirit of X-Wing: kek = HKDF(ss_mlkem || ss_x25519, info binding
 * the ephemeral key, the recipient's X25519 key, the ML-KEM ciphertext and every id), then
 * AES-256-GCM-SIV of the 32-byte group secret under kek. Breaking it needs breaking both X25519 and
 * ML-KEM-768.
 */
final class SpiderControl {

    static final byte TYPE_ANNOUNCE = 1;
    static final byte TYPE_KEYS = 2;
    static final byte TYPE_VOUCH = 3;

    static final byte VERDICT_APPROVE = 1;
    static final byte VERDICT_REJECT = 2;

    static final int MAX_ENTRIES_PER_MESSAGE = 4;
    private static final int ENTRY_BYTES = 8 + 8 + SpiderPq.MLKEM_CIPHERTEXT_BYTES + SpiderCrypto.KEY_BYTES + SpiderCrypto.TAG_BYTES;
    private static final int ANNOUNCE_BYTES = 2 + 8 * 4 + SpiderPq.ED25519_PUBLIC_BYTES + SpiderPq.X25519_BYTES + SpiderPq.MLKEM_PUBLIC_BYTES + SpiderPq.ED25519_SIGNATURE_BYTES;
    private static final int KEYS_FIXED_BYTES = 2 + 8 * 3 + SpiderPq.ED25519_PUBLIC_BYTES + SpiderPq.X25519_BYTES + SpiderPq.MLKEM_PUBLIC_BYTES
            + 8 + 4 + SpiderPq.X25519_BYTES + 1 + SpiderPq.ED25519_SIGNATURE_BYTES;
    static final int VOUCH_BYTES = 2 + 8 * 3 + SpiderPq.ED25519_PUBLIC_BYTES + 1 + 8 + 8 + 32 + 8 + SpiderPq.ED25519_SIGNATURE_BYTES;

    private SpiderControl() {
    }

    // ---- model ----------------------------------------------------------------------------------

    /** Public half of a device identity. */
    static final class Bundle {
        final long userId;
        final long deviceId;
        final byte[] ed25519;
        final byte[] x25519;
        final byte[] mlkem;

        Bundle(long userId, long deviceId, byte[] ed25519, byte[] x25519, byte[] mlkem) {
            this.userId = userId;
            this.deviceId = deviceId;
            this.ed25519 = ed25519;
            this.x25519 = x25519;
            this.mlkem = mlkem;
        }

        String key() {
            return userId + ":" + deviceId;
        }

        /** Binds an approval to exactly these public keys. */
        byte[] hash() {
            return sha256(label("bundle"), longBytes(userId), longBytes(deviceId), ed25519, x25519, mlkem);
        }

        /**
         * The safety code people compare by voice or in person: the 16 digits of {@link #code()} and eight more, 80 bits
         * together. Sixteen can be hit by trying for some days on a good graphics card, twenty-four cannot. Builds before
         * spider.33 show the first sixteen only, so an old and a new one agree as far as the old one goes.
         */
        String fullCode() {
            byte[] h = sha256(label("code"), ed25519, x25519, mlkem);
            String more = Long.toString((ByteBuffer.wrap(h, 8, 8).getLong() >>> 1) % 100_000_000L);
            StringBuilder sb = new StringBuilder(code()).append(' ');
            for (int i = more.length(); i < 8; i++) {
                sb.append('0');
            }
            sb.append(more);
            return sb.insert(sb.length() - 4, ' ').toString();
        }

        /** The beginning of the code, to name a device in a line of text: 16 digits in groups of four. */
        String code() {
            byte[] h = sha256(label("code"), ed25519, x25519, mlkem);
            long v = ByteBuffer.wrap(h, 0, 8).getLong();
            // v as an unsigned number, modulo 10^16 (v = 2q + b)
            long r = ((v >>> 1) % 5_000_000_000_000_000L) * 2 + (v & 1);
            String digits = Long.toString(r % 10_000_000_000_000_000L);
            StringBuilder sb = new StringBuilder();
            for (int i = digits.length(); i < 16; i++) {
                sb.append('0');
            }
            sb.append(digits);
            for (int i = 12; i > 0; i -= 4) {
                sb.insert(i, ' ');
            }
            return sb.toString();
        }
    }

    /** Private identity of this device. */
    static final class Identity {
        final Bundle bundle;
        final byte[] ed25519Private;
        final byte[] x25519Private;
        final byte[] mlkemPrivate;

        Identity(Bundle bundle, byte[] ed25519Private, byte[] x25519Private, byte[] mlkemPrivate) {
            this.bundle = bundle;
            this.ed25519Private = ed25519Private;
            this.x25519Private = x25519Private;
            this.mlkemPrivate = mlkemPrivate;
        }

        static Identity generate(long userId) {
            SpiderPq.KeyPair ed = SpiderPq.ed25519Generate();
            SpiderPq.KeyPair x = SpiderPq.x25519Generate();
            SpiderPq.KeyPair kem = SpiderPq.mlKemGenerate();
            long deviceId = ByteBuffer.wrap(SpiderCrypto.randomBytes(8)).getLong() & Long.MAX_VALUE;
            return new Identity(new Bundle(userId, deviceId, ed.publicKey, x.publicKey, kem.publicKey), ed.privateKey, x.privateKey, kem.privateKey);
        }
    }

    static final class Announce {
        final long chatId;
        final long created;
        final Bundle bundle;

        Announce(long chatId, long created, Bundle bundle) {
            this.chatId = chatId;
            this.created = created;
            this.bundle = bundle;
        }
    }

    static final class Keys {
        final long chatId;
        final Bundle sender;
        final long epochCreated;
        final int epochKeyId;
        final List<long[]> recipients = new ArrayList<>(); // {userId, deviceId}
        byte[] secretForMe; // filled by parseKeys() when one entry is ours

        Keys(long chatId, Bundle sender, long epochCreated, int epochKeyId) {
            this.chatId = chatId;
            this.sender = sender;
            this.epochCreated = epochCreated;
            this.epochKeyId = epochKeyId;
        }
    }

    /** A signed decision of one device about another: approve or reject. */
    static final class Vouch {
        final long chatId;
        final long userId;
        final long deviceId;
        final byte[] ed25519;
        final byte verdict;
        final long targetUserId;
        final long targetDeviceId;
        final byte[] targetHash;
        final long created;
        /** The whole signed envelope, kept so the record can be stored and re-verified. */
        final byte[] raw;

        Vouch(long chatId, long userId, long deviceId, byte[] ed25519, byte verdict, long targetUserId, long targetDeviceId,
              byte[] targetHash, long created, byte[] raw) {
            this.chatId = chatId;
            this.userId = userId;
            this.deviceId = deviceId;
            this.ed25519 = ed25519;
            this.verdict = verdict;
            this.targetUserId = targetUserId;
            this.targetDeviceId = targetDeviceId;
            this.targetHash = targetHash;
            this.created = created;
            this.raw = raw;
        }

        String key() {
            return userId + ":" + deviceId;
        }

        String targetKey() {
            return targetUserId + ":" + targetDeviceId;
        }

        boolean approves() {
            return verdict == VERDICT_APPROVE;
        }

        /** Same decision by the same device about the same target (re-sent or re-delivered). */
        String id() {
            return key() + ">" + targetKey() + ":" + verdict + ":" + toHex(targetHash);
        }
    }

    // ---- VOUCH ----------------------------------------------------------------------------------

    static String vouch(Identity me, long chatId, Bundle target, byte verdict, long created) {
        return SpiderCodec.wrapBytes(vouchBytes(me, chatId, target, verdict, created));
    }

    static byte[] vouchBytes(Identity me, long chatId, Bundle target, byte verdict, long created) {
        ByteBuffer b = ByteBuffer.allocate(VOUCH_BYTES);
        b.put(SpiderCodec.CONTROL).put(TYPE_VOUCH);
        b.putLong(chatId).putLong(me.bundle.userId).putLong(me.bundle.deviceId).put(me.bundle.ed25519);
        b.put(verdict).putLong(target.userId).putLong(target.deviceId).put(target.hash()).putLong(created);
        byte[] signed = SpiderCodec.slice(b.array(), 0, b.position());
        b.put(SpiderPq.ed25519Sign(me.ed25519Private, concat(label("vouch"), signed)));
        return b.array();
    }

    /**
     * Null if malformed or the signature does not verify against the key in the message. The
     * caller checks that this key is the pinned key of the device the message claims to be from.
     */
    static Vouch parseVouch(byte[] raw) {
        if (raw == null || raw.length != VOUCH_BYTES || raw[0] != SpiderCodec.CONTROL || raw[1] != TYPE_VOUCH) {
            return null;
        }
        ByteBuffer b = ByteBuffer.wrap(raw, 2, raw.length - 2);
        long chatId = b.getLong();
        long userId = b.getLong();
        long deviceId = b.getLong();
        byte[] ed = take(b, SpiderPq.ED25519_PUBLIC_BYTES);
        byte verdict = b.get();
        long targetUser = b.getLong();
        long targetDevice = b.getLong();
        byte[] targetHash = take(b, 32);
        long created = b.getLong();
        int signedLength = b.position();
        byte[] sig = take(b, SpiderPq.ED25519_SIGNATURE_BYTES);
        if (verdict != VERDICT_APPROVE && verdict != VERDICT_REJECT) {
            return null;
        }
        if (!SpiderPq.ed25519Verify(ed, concat(label("vouch"), SpiderCodec.slice(raw, 0, signedLength)), sig)) {
            return null;
        }
        return new Vouch(chatId, userId, deviceId, ed, verdict, targetUser, targetDevice, targetHash, created, raw.clone());
    }

    // ---- ANNOUNCE -------------------------------------------------------------------------------

    static String announce(Identity me, long chatId, long created) {
        ByteBuffer b = ByteBuffer.allocate(ANNOUNCE_BYTES);
        b.put(SpiderCodec.CONTROL).put(TYPE_ANNOUNCE);
        b.putLong(chatId).putLong(me.bundle.userId).putLong(me.bundle.deviceId).putLong(created);
        b.put(me.bundle.ed25519).put(me.bundle.x25519).put(me.bundle.mlkem);
        byte[] signed = SpiderCodec.slice(b.array(), 0, b.position());
        b.put(SpiderPq.ed25519Sign(me.ed25519Private, concat(label("announce"), signed)));
        return SpiderCodec.wrapBytes(b.array());
    }

    /** Null if malformed or the signature does not verify. */
    static Announce parseAnnounce(byte[] raw) {
        if (raw.length != ANNOUNCE_BYTES || raw[0] != SpiderCodec.CONTROL || raw[1] != TYPE_ANNOUNCE) {
            return null;
        }
        ByteBuffer b = ByteBuffer.wrap(raw, 2, raw.length - 2);
        long chatId = b.getLong();
        long userId = b.getLong();
        long deviceId = b.getLong();
        long created = b.getLong();
        byte[] ed = take(b, SpiderPq.ED25519_PUBLIC_BYTES);
        byte[] x = take(b, SpiderPq.X25519_BYTES);
        byte[] kem = take(b, SpiderPq.MLKEM_PUBLIC_BYTES);
        int signedLength = b.position();
        byte[] sig = take(b, SpiderPq.ED25519_SIGNATURE_BYTES);
        if (!SpiderPq.ed25519Verify(ed, concat(label("announce"), SpiderCodec.slice(raw, 0, signedLength)), sig)) {
            return null;
        }
        if (!SpiderPq.isValidX25519Public(x) || !SpiderPq.isValidMlKemPublic(kem)) {
            return null;
        }
        return new Announce(chatId, created, new Bundle(userId, deviceId, ed, x, kem));
    }

    // ---- KEYS -----------------------------------------------------------------------------------

    /** One message per at most {@link #MAX_ENTRIES_PER_MESSAGE} recipients. Skips any recipient with invalid keys. */
    static List<String> keys(Identity me, long chatId, long epochCreated, byte[] groupSecret, int epochKeyId, List<Bundle> recipients) {
        List<Bundle> valid = new ArrayList<>(recipients.size());
        for (Bundle r : recipients) {
            if (r != null && SpiderPq.isValidX25519Public(r.x25519) && SpiderPq.isValidMlKemPublic(r.mlkem)) {
                valid.add(r);
            }
        }
        List<String> out = new ArrayList<>();
        for (int from = 0; from < valid.size(); from += MAX_ENTRIES_PER_MESSAGE) {
            List<Bundle> part = valid.subList(from, Math.min(valid.size(), from + MAX_ENTRIES_PER_MESSAGE));
            String msg = keysMessage(me, chatId, epochCreated, groupSecret, epochKeyId, part);
            if (msg != null) {
                out.add(msg);
            }
        }
        return out;
    }

    private static String keysMessage(Identity me, long chatId, long epochCreated, byte[] groupSecret, int epochKeyId, List<Bundle> part) {
        SpiderPq.KeyPair eph = SpiderPq.x25519Generate();
        List<byte[]> entries = new ArrayList<>(part.size());
        for (Bundle r : part) {
            try {
                byte[][] kem = SpiderPq.mlKemEncapsulate(r.mlkem);
                byte[] ssX = SpiderPq.x25519(eph.privateKey, r.x25519);
                byte[] kek = kek(kem[1], ssX, eph.publicKey, r.x25519, kem[0], chatId, me.bundle.userId, me.bundle.deviceId, r.userId, r.deviceId, epochKeyId);
                byte[] wrapped = SpiderCrypto.aeadSeal(kek, new byte[SpiderCrypto.NONCE_BYTES], groupSecret, label("entry"));
                ByteBuffer eb = ByteBuffer.allocate(ENTRY_BYTES);
                eb.putLong(r.userId).putLong(r.deviceId).put(kem[0]).put(wrapped);
                entries.add(eb.array());
            } catch (Throwable ignore) {
                // Skip a corrupted/malicious recipient key rather than crashing or aborting other recipients.
            }
        }
        if (entries.isEmpty()) {
            return null;
        }
        ByteBuffer b = ByteBuffer.allocate(KEYS_FIXED_BYTES + entries.size() * ENTRY_BYTES);
        b.put(SpiderCodec.CONTROL).put(TYPE_KEYS);
        b.putLong(chatId).putLong(me.bundle.userId).putLong(me.bundle.deviceId).put(me.bundle.ed25519).put(me.bundle.x25519).put(me.bundle.mlkem);
        b.putLong(epochCreated).putInt(epochKeyId).put(eph.publicKey).put((byte) entries.size());
        for (byte[] entry : entries) {
            b.put(entry);
        }
        byte[] signed = SpiderCodec.slice(b.array(), 0, b.position());
        b.put(SpiderPq.ed25519Sign(me.ed25519Private, concat(label("keys"), signed)));
        return SpiderCodec.wrapBytes(b.array());
    }

    /**
     * Verifies the signature (against the key embedded in the message; the caller checks it
     * against the pinned one) and, if one entry is for {@code me}, unwraps the group secret.
     * Null if malformed or forged.
     */
    static Keys parseKeys(byte[] raw, Identity me) {
        if (raw.length < KEYS_FIXED_BYTES || raw[0] != SpiderCodec.CONTROL || raw[1] != TYPE_KEYS) {
            return null;
        }
        ByteBuffer b = ByteBuffer.wrap(raw, 2, raw.length - 2);
        long chatId = b.getLong();
        long senderUser = b.getLong();
        long senderDevice = b.getLong();
        byte[] senderEd = take(b, SpiderPq.ED25519_PUBLIC_BYTES);
        byte[] senderX = take(b, SpiderPq.X25519_BYTES);
        byte[] senderKem = take(b, SpiderPq.MLKEM_PUBLIC_BYTES);
        long epochCreated = b.getLong();
        int epochKeyId = b.getInt();
        byte[] ephPub = take(b, SpiderPq.X25519_BYTES);
        int count = b.get() & 0xff;
        if (count == 0 || count > MAX_ENTRIES_PER_MESSAGE || raw.length != KEYS_FIXED_BYTES + count * ENTRY_BYTES) {
            return null;
        }
        int entriesAt = b.position();
        int signedLength = entriesAt + count * ENTRY_BYTES;
        byte[] sig = SpiderCodec.slice(raw, signedLength, SpiderPq.ED25519_SIGNATURE_BYTES);
        if (!SpiderPq.ed25519Verify(senderEd, concat(label("keys"), SpiderCodec.slice(raw, 0, signedLength)), sig)) {
            return null;
        }
        if (!SpiderPq.isValidX25519Public(senderX) || !SpiderPq.isValidMlKemPublic(senderKem)) {
            return null;
        }
        Keys keys = new Keys(chatId, new Bundle(senderUser, senderDevice, senderEd, senderX, senderKem), epochCreated, epochKeyId);
        for (int i = 0; i < count; i++) {
            long userId = b.getLong();
            long deviceId = b.getLong();
            byte[] ct = take(b, SpiderPq.MLKEM_CIPHERTEXT_BYTES);
            byte[] wrapped = take(b, SpiderCrypto.KEY_BYTES + SpiderCrypto.TAG_BYTES);
            keys.recipients.add(new long[]{userId, deviceId});
            if (me != null && userId == me.bundle.userId && deviceId == me.bundle.deviceId && keys.secretForMe == null
                    && !isAllZero(me.mlkemPrivate) && !isAllZero(me.x25519Private)) {
                try {
                    byte[] ssKem = SpiderPq.mlKemDecapsulate(me.mlkemPrivate, ct);
                    byte[] ssX = SpiderPq.x25519(me.x25519Private, ephPub);
                    byte[] kek = kek(ssKem, ssX, ephPub, me.bundle.x25519, ct, chatId, senderUser, senderDevice, userId, deviceId, epochKeyId);
                    byte[] opened = SpiderCrypto.aeadOpen(kek, new byte[SpiderCrypto.NONCE_BYTES], wrapped, label("entry"));
                    if (opened != null && opened.length == SpiderCrypto.KEY_BYTES) {
                        keys.secretForMe = opened;
                    }
                } catch (SpiderCrypto.AuthenticationException ignore) {
                    // Not decryptable for us: treat as if it were not addressed to us.
                }
            }
        }
        return keys;
    }

    static boolean isAllZero(byte[] a) {
        if (a == null || a.length == 0) {
            return true;
        }
        for (byte b : a) {
            if (b != 0) {
                return false;
            }
        }
        return true;
    }

    /** True if {@code wire} is a syntactically valid, properly signed key-exchange packet. */
    static boolean isValidControl(String wire) {
        byte[] raw = SpiderCodec.unwrapBytes(wire);
        if (raw == null || raw.length < 2 || raw[0] != SpiderCodec.CONTROL) {
            return false;
        }
        if (raw[1] == TYPE_ANNOUNCE) {
            return parseAnnounce(raw) != null;
        } else if (raw[1] == TYPE_KEYS) {
            return parseKeys(raw, null) != null;
        } else if (raw[1] == TYPE_VOUCH) {
            return parseVouch(raw) != null;
        }
        return false;
    }

    /** Extracts the chatId header of a CONTROL packet without full signature verification, or 0 if malformed. */
    static long chatIdOf(String wire) {
        byte[] raw = SpiderCodec.unwrapBytes(wire);
        if (raw == null || raw.length < 10 || raw[0] != SpiderCodec.CONTROL) {
            return 0;
        }
        byte t = raw[1];
        if (t != TYPE_ANNOUNCE && t != TYPE_KEYS && t != TYPE_VOUCH) {
            return 0;
        }
        return ByteBuffer.wrap(raw, 2, 8).getLong();
    }

    // ---- helpers --------------------------------------------------------------------------------

    private static byte[] kek(byte[] ssKem, byte[] ssX, byte[] ephPub, byte[] recipientX, byte[] kemCt, long chatId,
                              long senderUser, long senderDevice, long userId, long deviceId, int epochKeyId) {
        byte[] kekLabel = label("kek");
        byte[] info = ByteBuffer.allocate(kekLabel.length + 32 + 32 + 32 + 8 * 5 + 4)
                .put(kekLabel).put(ephPub).put(recipientX).put(sha256(kemCt))
                .putLong(chatId).putLong(senderUser).putLong(senderDevice).putLong(userId).putLong(deviceId).putInt(epochKeyId)
                .array();
        return SpiderCrypto.hkdf(concat(ssKem, ssX), null, info, SpiderCrypto.KEY_BYTES);
    }

    static byte[] label(String name) {
        return ("spidergram/1/" + name).getBytes(StandardCharsets.US_ASCII);
    }

    private static byte[] take(ByteBuffer b, int n) {
        byte[] out = new byte[n];
        b.get(out);
        return out;
    }

    static byte[] concat(byte[]... parts) {
        int n = 0;
        for (byte[] p : parts) {
            n += p.length;
        }
        byte[] out = new byte[n];
        int at = 0;
        for (byte[] p : parts) {
            System.arraycopy(p, 0, out, at, p.length);
            at += p.length;
        }
        return out;
    }

    static byte[] longBytes(long v) {
        return ByteBuffer.allocate(8).putLong(v).array();
    }

    static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte x : bytes) {
            sb.append(Character.forDigit((x >> 4) & 0xf, 16)).append(Character.forDigit(x & 0xf, 16));
        }
        return sb.toString();
    }

    static byte[] sha256(byte[]... parts) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            for (byte[] p : parts) {
                md.update(p);
            }
            return md.digest();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
