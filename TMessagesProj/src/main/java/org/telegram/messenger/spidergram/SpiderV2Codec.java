/*
 * Spidergram v2: pure binary protocol codec & cryptographic derivations (B1, B2, B3).
 * Pure Java (no Android or Telegram classes), byte-for-byte identical to Desktop src/spidergram/v2/codec.ts.
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

/**
 * Wire formats and HKDF/AEAD/Ed25519/hybrid-KEM helpers for Spidergram v2.
 *
 * <p>Uses only audited primitives from {@link SpiderCrypto} and {@link SpiderPq} (Bouncy Castle).
 */
public final class SpiderV2Codec {

    public static final byte VERSION_MSG_V2 = 3;
    public static final byte VERSION_SVC_V2 = 4;

    public static final byte TYPE_ANNOUNCE_V2 = 0x11;
    public static final byte TYPE_KEYS_V2 = 0x12;
    public static final byte TYPE_VOUCH_V2 = 0x13;
    public static final byte TYPE_MEMBERS_V2 = 0x14;

    public static final int CAPS_LEVEL_V2 = 4;

    public static final int ANNOUNCE_FLAG_NEED_EPOCH = 1;
    public static final int KEYS_FLAG_MEMBERS_INLINE = 1;

    public static final byte VERDICT_APPROVE = 1;
    public static final byte VERDICT_REJECT = 2;

    public static final int EPOCH_ID_BYTES = 8;
    public static final int MEMBERS_HASH_BYTES = 32;
    public static final int MSG_RAND_BYTES = 8;
    public static final int MEMBER_ENTRY_BYTES = 8 + 8 + SpiderPq.ED25519_PUBLIC_BYTES; // 48
    public static final int V2_AUTH_BYTES = 1 + 1 + 8 + 4 + 32 + 8 + 2 + 4 + 1 + 8 + 32 + 64; // 165
    public static final byte V2_AUTH_VERSION = 1;

    public static final int MAX_MEMBERS = 4096;
    public static final int INLINE_MEMBERS_LIMIT = 32;
    public static final int MAX_ENTRIES_INLINE = 3;
    public static final int MAX_ENTRIES_EXTERNAL = 4;
    public static final int MAX_CHAIN_INDEX = 16384;

    private static final int FLAG_DEFLATE = 1;
    private static final int FLAG_MEDIA = 2;
    private static final int FLAG_PACKED = 4;

    private static final int MSG_HEADER_BYTES = 1 + EPOCH_ID_BYTES + 2 + 4; // 15
    private static final int SVC_HEADER_BYTES = 1 + 1 + EPOCH_ID_BYTES + SpiderCrypto.NONCE_BYTES; // 22
    private static final int KEYS_ENTRY_BYTES = 8 + 8 + 4 + SpiderPq.MLKEM_CIPHERTEXT_BYTES + SpiderCrypto.KEY_BYTES + SpiderCrypto.TAG_BYTES; // 1156
    private static final int ANNOUNCE_V2_BYTES = 2 + 8 + 8 + 8 + 8 + 2 + 1
            + SpiderPq.ED25519_PUBLIC_BYTES + 4 + 8 + SpiderPq.X25519_BYTES + SpiderPq.MLKEM_PUBLIC_BYTES
            + SpiderPq.ED25519_SIGNATURE_BYTES; // 1361
    private static final int VOUCH_V2_BYTES = 2 + 8 + 8 + 8 + SpiderPq.ED25519_PUBLIC_BYTES
            + 1 + 8 + 8 + 32 + 8 + SpiderPq.ED25519_SIGNATURE_BYTES; // 179

    private static final byte[] ZERO_NONCE = new byte[SpiderCrypto.NONCE_BYTES];

    private static final byte[] LBL_IDENTITY = ascii("spidergram/2/identity");
    private static final byte[] LBL_CODE = ascii("spidergram/2/code");
    private static final byte[] LBL_MEMBERS = ascii("spidergram/2/members");
    private static final byte[] LBL_EPOCH_ID = ascii("spidergram/2/epoch-id");
    private static final byte[] LBL_CHAIN = ascii("spidergram/2/chain");
    private static final byte[] LBL_MSG_KEY = ascii("spidergram/2/msg");
    private static final byte[] LBL_NEXT_KEY = ascii("spidergram/2/next");
    private static final byte[] LBL_RELAY = ascii("spidergram/2/relay");
    private static final byte[] LBL_RELAY_ITEM = ascii("spidergram/2/relay-item");
    private static final byte[] LBL_DRAFT = ascii("spidergram/2/draft");
    private static final byte[] LBL_CALL = ascii("spidergram/2/call");
    private static final byte[] LBL_ANNOUNCE = ascii("spidergram/2/announce");
    private static final byte[] LBL_VOUCH = ascii("spidergram/2/vouch");
    private static final byte[] LBL_KEYS = ascii("spidergram/2/keys");
    private static final byte[] LBL_MEMBERS_PKT = ascii("spidergram/2/members-pkt");
    private static final byte[] LBL_KEK = ascii("spidergram/2/kek");
    private static final byte[] LBL_ENTRY = ascii("spidergram/2/entry");
    private static final byte[] LBL_SIG = ascii("spidergram/2/sig");
    private static final byte[] LBL_SVC = ascii("spidergram/2/svc");

    private SpiderV2Codec() {
    }

    // ---- Data models ----------------------------------------------------------------------------

    public static final class Member {
        public final long userId;
        public final long deviceId;
        public final byte[] ed25519Pub;

        public Member(long userId, long deviceId, byte[] ed25519Pub) {
            if (ed25519Pub == null || ed25519Pub.length != SpiderPq.ED25519_PUBLIC_BYTES) {
                throw new IllegalArgumentException("bad ed25519Pub");
            }
            this.userId = userId;
            this.deviceId = deviceId;
            this.ed25519Pub = ed25519Pub.clone();
        }

        public String key() {
            return userId + ":" + deviceId;
        }
    }

    public static final class RecipientPreKey {
        public final long userId;
        public final long deviceId;
        public final int preKeyId;
        public final byte[] x25519Pub;
        public final byte[] mlkemPub;

        public RecipientPreKey(long userId, long deviceId, int preKeyId, byte[] x25519Pub, byte[] mlkemPub) {
            this.userId = userId;
            this.deviceId = deviceId;
            this.preKeyId = preKeyId;
            this.x25519Pub = x25519Pub.clone();
            this.mlkemPub = mlkemPub.clone();
        }
    }

    public static final class PreKeySecret {
        public final int preKeyId;
        public final byte[] x25519Priv;
        public final byte[] x25519Pub;
        public final byte[] mlkemPriv;
        public final byte[] mlkemPub;

        public PreKeySecret(int preKeyId, byte[] x25519Priv, byte[] x25519Pub, byte[] mlkemPriv, byte[] mlkemPub) {
            this.preKeyId = preKeyId;
            this.x25519Priv = x25519Priv;
            this.x25519Pub = x25519Pub;
            this.mlkemPriv = mlkemPriv;
            this.mlkemPub = mlkemPub;
        }
    }

    public interface PreKeyResolver {
        PreKeySecret resolve(int preKeyId);
    }

    public static final class ServiceKeys {
        public final byte[] relayKey;
        public final byte[] relayItemKey;
        public final byte[] draftKey;
        public final byte[] callKey;

        public ServiceKeys(byte[] relayKey, byte[] relayItemKey, byte[] draftKey, byte[] callKey) {
            this.relayKey = relayKey;
            this.relayItemKey = relayItemKey;
            this.draftKey = draftKey;
            this.callKey = callKey;
        }
    }

    public static final class AnnounceV2 {
        public final long chatId;
        public final long userId;
        public final long deviceId;
        public final long created;
        public final int capsLevel;
        public final int flags;
        public final byte[] ed25519Pub;
        public final int preKeyId;
        public final long preKeyCreated;
        public final byte[] x25519Pub;
        public final byte[] mlkemPub;

        public AnnounceV2(long chatId, long userId, long deviceId, long created, int capsLevel, int flags,
                          byte[] ed25519Pub, int preKeyId, long preKeyCreated, byte[] x25519Pub, byte[] mlkemPub) {
            this.chatId = chatId;
            this.userId = userId;
            this.deviceId = deviceId;
            this.created = created;
            this.capsLevel = capsLevel;
            this.flags = flags;
            this.ed25519Pub = ed25519Pub;
            this.preKeyId = preKeyId;
            this.preKeyCreated = preKeyCreated;
            this.x25519Pub = x25519Pub;
            this.mlkemPub = mlkemPub;
        }

        public boolean needsEpoch() {
            return (flags & ANNOUNCE_FLAG_NEED_EPOCH) != 0;
        }
    }

    public static final class VouchV2 {
        public final long chatId;
        public final long userId;
        public final long deviceId;
        public final byte[] ed25519Pub;
        public final byte verdict;
        public final long targetUserId;
        public final long targetDeviceId;
        public final byte[] targetIdentityHash;
        public final long created;

        public VouchV2(long chatId, long userId, long deviceId, byte[] ed25519Pub, byte verdict,
                       long targetUserId, long targetDeviceId, byte[] targetIdentityHash, long created) {
            this.chatId = chatId;
            this.userId = userId;
            this.deviceId = deviceId;
            this.ed25519Pub = ed25519Pub;
            this.verdict = verdict;
            this.targetUserId = targetUserId;
            this.targetDeviceId = targetDeviceId;
            this.targetIdentityHash = targetIdentityHash;
            this.created = created;
        }
    }

    public static final class MembersV2 {
        public final long chatId;
        public final long senderUserId;
        public final long senderDeviceId;
        public final byte[] senderEd25519;
        public final byte[] epochId;
        public final byte[] membersHash;
        public final List<Member> members;

        public MembersV2(long chatId, long senderUserId, long senderDeviceId, byte[] senderEd25519,
                         byte[] epochId, byte[] membersHash, List<Member> members) {
            this.chatId = chatId;
            this.senderUserId = senderUserId;
            this.senderDeviceId = senderDeviceId;
            this.senderEd25519 = senderEd25519;
            this.epochId = epochId;
            this.membersHash = membersHash;
            this.members = members;
        }
    }

    public static final class KeysV2 {
        public final long chatId;
        public final long senderUserId;
        public final long senderDeviceId;
        public final byte[] senderEd25519;
        public final int senderCapsLevel;
        public final int senderPreKeyId;
        public final long senderPreKeyCreated;
        public final byte[] senderX25519;
        public final byte[] senderMlKem;
        public final int epochSeq;
        public final long epochCreated;
        public final byte[] epochId;
        public final byte[] membersHash;
        public final int partIndex;
        public final int partTotal;
        public final List<Member> inlineMembers; // null if not inlined
        public final List<long[]> recipients = new ArrayList<>(); // {userId, deviceId, preKeyId}
        public byte[] epochSecretForMe;
        public int matchedPreKeyId;
        public boolean myEntryFound;

        public KeysV2(long chatId, long senderUserId, long senderDeviceId, byte[] senderEd25519,
                      int senderCapsLevel, int senderPreKeyId, long senderPreKeyCreated,
                      byte[] senderX25519, byte[] senderMlKem,
                      int epochSeq, long epochCreated, byte[] epochId, byte[] membersHash,
                      int partIndex, int partTotal, List<Member> inlineMembers) {
            this.chatId = chatId;
            this.senderUserId = senderUserId;
            this.senderDeviceId = senderDeviceId;
            this.senderEd25519 = senderEd25519;
            this.senderCapsLevel = senderCapsLevel;
            this.senderPreKeyId = senderPreKeyId;
            this.senderPreKeyCreated = senderPreKeyCreated;
            this.senderX25519 = senderX25519;
            this.senderMlKem = senderMlKem;
            this.epochSeq = epochSeq;
            this.epochCreated = epochCreated;
            this.epochId = epochId;
            this.membersHash = membersHash;
            this.partIndex = partIndex;
            this.partTotal = partTotal;
            this.inlineMembers = inlineMembers;
        }
    }

    public static final class SealedMessage {
        public final String wire;
        public final byte[] raw;
        public final byte[] wireId;
        public final byte[] v2Auth;
        public final byte[] msgRand;

        public SealedMessage(String wire, byte[] raw, byte[] wireId, byte[] v2Auth, byte[] msgRand) {
            this.wire = wire;
            this.raw = raw;
            this.wireId = wireId;
            this.v2Auth = v2Auth;
            this.msgRand = msgRand;
        }
    }

    public static final class ParsedMessageV2 {
        public final byte[] epochId;
        public final int senderIdx;
        public final int msgIndex;
        public final byte[] header;
        public final byte[] sealed;

        public ParsedMessageV2(byte[] epochId, int senderIdx, int msgIndex, byte[] header, byte[] sealed) {
            this.epochId = epochId;
            this.senderIdx = senderIdx;
            this.msgIndex = msgIndex;
            this.header = header;
            this.sealed = sealed;
        }
    }

    public enum OpenStatus {
        OK,
        DECRYPT_FAILED,
        INVALID_SIGNATURE
    }

    public static final class OpenedMessageV2 {
        public final OpenStatus status;
        public final byte[] body;
        public final boolean isMedia;
        public final byte[] v2Auth;
        public final byte[] msgRand;

        private OpenedMessageV2(OpenStatus status, byte[] body, boolean isMedia, byte[] v2Auth, byte[] msgRand) {
            this.status = status;
            this.body = body;
            this.isMedia = isMedia;
            this.v2Auth = v2Auth;
            this.msgRand = msgRand;
        }

        public static OpenedMessageV2 ok(byte[] body, boolean isMedia, byte[] v2Auth, byte[] msgRand) {
            return new OpenedMessageV2(OpenStatus.OK, body, isMedia, v2Auth, msgRand);
        }

        public static OpenedMessageV2 decryptFailed() {
            return new OpenedMessageV2(OpenStatus.DECRYPT_FAILED, null, false, null, null);
        }

        public static OpenedMessageV2 invalidSignature() {
            return new OpenedMessageV2(OpenStatus.INVALID_SIGNATURE, null, false, null, null);
        }
    }

    // ---- Identity & safety codes ----------------------------------------------------------------

    public static byte[] identityHash(long userId, long deviceId, byte[] ed25519Pub) {
        if (ed25519Pub == null || ed25519Pub.length != SpiderPq.ED25519_PUBLIC_BYTES) {
            throw new IllegalArgumentException("bad ed25519Pub");
        }
        return SpiderControl.sha256(LBL_IDENTITY, SpiderControl.longBytes(userId), SpiderControl.longBytes(deviceId), ed25519Pub);
    }

    /** Short 16-digit safety code derived solely from the permanent Ed25519 identity key. */
    public static String safetyCode16(byte[] ed25519Pub) {
        byte[] h = SpiderControl.sha256(LBL_CODE, ed25519Pub);
        long v = ByteBuffer.wrap(h, 0, 8).getLong();
        long r = ((v >>> 1) % 5_000_000_000_000_000L) * 2 + (v & 1);
        String digits = Long.toString(r % 10_000_000_000_000_000L);
        StringBuilder sb = new StringBuilder();
        for (int i = digits.length(); i < 16; i++) {
            sb.append('0');
        }
        sb.append(digits);
        for (int i = 12; i > 0; i -= 4) {
            sb.insert(i, '\u00a0');
        }
        return sb.toString();
    }

    /** Full 24-digit (80-bit) safety code derived solely from the permanent Ed25519 identity key. */
    public static String fullSafetyCode24(byte[] ed25519Pub) {
        byte[] h = SpiderControl.sha256(LBL_CODE, ed25519Pub);
        String more = Long.toString((ByteBuffer.wrap(h, 8, 8).getLong() >>> 1) % 100_000_000L);
        StringBuilder sb = new StringBuilder(safetyCode16(ed25519Pub)).append(' ');
        for (int i = more.length(); i < 8; i++) {
            sb.append('0');
        }
        sb.append(more);
        return sb.insert(sb.length() - 4, ' ').toString();
    }

    // ---- Canonical D list, membersHash, epochId, and key derivations ----------------------------

    public static List<Member> canonicalMembers(List<Member> input) {
        if (input == null || input.isEmpty() || input.size() > MAX_MEMBERS) {
            throw new IllegalArgumentException("invalid member count");
        }
        List<Member> sorted = new ArrayList<>(input);
        Collections.sort(sorted, (a, b) -> {
            int c = Long.compare(a.userId, b.userId);
            return c != 0 ? c : Long.compare(a.deviceId, b.deviceId);
        });
        for (int i = 1; i < sorted.size(); i++) {
            Member prev = sorted.get(i - 1);
            Member cur = sorted.get(i);
            if (prev.userId == cur.userId && prev.deviceId == cur.deviceId) {
                throw new IllegalArgumentException("duplicate member in D");
            }
        }
        return sorted;
    }

    public static boolean isCanonicalOrder(List<Member> members) {
        if (members == null || members.isEmpty() || members.size() > MAX_MEMBERS) {
            return false;
        }
        for (int i = 1; i < members.size(); i++) {
            Member prev = members.get(i - 1);
            Member cur = members.get(i);
            int c = Long.compare(prev.userId, cur.userId);
            if (c > 0 || (c == 0 && Long.compare(prev.deviceId, cur.deviceId) >= 0)) {
                return false;
            }
        }
        return true;
    }

    public static byte[] computeMembersHash(List<Member> canonical) {
        if (!isCanonicalOrder(canonical)) {
            throw new IllegalArgumentException("members must be canonical");
        }
        ByteBuffer b = ByteBuffer.allocate(LBL_MEMBERS.length + 2 + canonical.size() * MEMBER_ENTRY_BYTES);
        b.put(LBL_MEMBERS);
        b.putShort((short) canonical.size());
        for (Member m : canonical) {
            b.putLong(m.userId).putLong(m.deviceId).put(m.ed25519Pub);
        }
        return SpiderControl.sha256(b.array());
    }

    public static byte[] computeEpochId(long chatId, int epochSeq, long epochCreated,
                                        long creatorUserId, long creatorDeviceId,
                                        byte[] membersHash, byte[] epochSecret) {
        if (membersHash == null || membersHash.length != MEMBERS_HASH_BYTES
                || epochSecret == null || epochSecret.length != SpiderCrypto.KEY_BYTES) {
            throw new IllegalArgumentException("bad epochId inputs");
        }
        ByteBuffer b = ByteBuffer.allocate(LBL_EPOCH_ID.length + 8 + 4 + 8 + 8 + 8 + 32 + 32);
        b.put(LBL_EPOCH_ID)
                .putLong(chatId)
                .putInt(epochSeq)
                .putLong(epochCreated)
                .putLong(creatorUserId)
                .putLong(creatorDeviceId)
                .put(membersHash)
                .put(epochSecret);
        byte[] full = SpiderControl.sha256(b.array());
        return SpiderCodec.slice(full, 0, EPOCH_ID_BYTES);
    }

    public static byte[] deriveChainKey0(byte[] epochSecret, long chatId, byte[] epochId, int epochSeq,
                                         byte[] membersHash, Member member, int idx) {
        ByteBuffer info = ByteBuffer.allocate(LBL_CHAIN.length + 8 + EPOCH_ID_BYTES + 4 + MEMBERS_HASH_BYTES + 8 + 8 + 2);
        info.put(LBL_CHAIN)
                .putLong(chatId)
                .put(epochId)
                .putInt(epochSeq)
                .put(membersHash)
                .putLong(member.userId)
                .putLong(member.deviceId)
                .putShort((short) idx);
        return SpiderCrypto.hkdf(epochSecret, null, info.array(), SpiderCrypto.KEY_BYTES);
    }

    public static ServiceKeys deriveServiceKeys(byte[] epochSecret, long chatId, byte[] epochId) {
        return new ServiceKeys(
                deriveSvcKey(epochSecret, LBL_RELAY, chatId, epochId),
                deriveSvcKey(epochSecret, LBL_RELAY_ITEM, chatId, epochId),
                deriveSvcKey(epochSecret, LBL_DRAFT, chatId, epochId),
                deriveSvcKey(epochSecret, LBL_CALL, chatId, epochId)
        );
    }

    private static byte[] deriveSvcKey(byte[] epochSecret, byte[] label, long chatId, byte[] epochId) {
        ByteBuffer info = ByteBuffer.allocate(label.length + 8 + EPOCH_ID_BYTES);
        info.put(label).putLong(chatId).put(epochId);
        return SpiderCrypto.hkdf(epochSecret, null, info.array(), SpiderCrypto.KEY_BYTES);
    }

    public static byte[] deriveMsgKey(byte[] chainKey, long chatId, byte[] epochId, int senderIdx, int msgIndex) {
        return stepKey(chainKey, LBL_MSG_KEY, chatId, epochId, senderIdx, msgIndex);
    }

    public static byte[] deriveNextChainKey(byte[] chainKey, long chatId, byte[] epochId, int senderIdx, int msgIndex) {
        return stepKey(chainKey, LBL_NEXT_KEY, chatId, epochId, senderIdx, msgIndex);
    }

    private static byte[] stepKey(byte[] chainKey, byte[] label, long chatId, byte[] epochId, int senderIdx, int msgIndex) {
        ByteBuffer info = ByteBuffer.allocate(label.length + 8 + EPOCH_ID_BYTES + 2 + 4);
        info.put(label).putLong(chatId).put(epochId).putShort((short) senderIdx).putInt(msgIndex);
        return SpiderCrypto.hkdf(chainKey, null, info.array(), SpiderCrypto.KEY_BYTES);
    }

    // ---- ANNOUNCE_V2 (0x02 0x11) ----------------------------------------------------------------

    public static String buildAnnounceV2(long chatId, long userId, long deviceId, long created,
                                         int capsLevel, int flags, byte[] ed25519Pub, byte[] ed25519Priv,
                                         int preKeyId, long preKeyCreated, byte[] x25519Pub, byte[] mlkemPub) {
        if (preKeyId <= 0 || !SpiderPq.isValidX25519Public(x25519Pub) || !SpiderPq.isValidMlKemPublic(mlkemPub)) {
            throw new IllegalArgumentException("invalid preKey");
        }
        ByteBuffer b = ByteBuffer.allocate(ANNOUNCE_V2_BYTES);
        b.put(SpiderCodec.CONTROL).put(TYPE_ANNOUNCE_V2);
        b.putLong(chatId).putLong(userId).putLong(deviceId).putLong(created);
        b.putShort((short) capsLevel).put((byte) flags);
        b.put(ed25519Pub);
        b.putInt(preKeyId).putLong(preKeyCreated).put(x25519Pub).put(mlkemPub);
        byte[] signed = SpiderCodec.slice(b.array(), 0, b.position());
        b.put(SpiderPq.ed25519Sign(ed25519Priv, SpiderControl.concat(LBL_ANNOUNCE, signed)));
        return SpiderCodec.wrapBytes(b.array());
    }

    public static AnnounceV2 parseAnnounceV2(String wire) {
        byte[] raw = SpiderCodec.unwrapBytes(wire);
        return parseAnnounceV2Bytes(raw);
    }

    public static AnnounceV2 parseAnnounceV2Bytes(byte[] raw) {
        if (raw == null || raw.length != ANNOUNCE_V2_BYTES
                || raw[0] != SpiderCodec.CONTROL || raw[1] != TYPE_ANNOUNCE_V2) {
            return null;
        }
        ByteBuffer b = ByteBuffer.wrap(raw, 2, raw.length - 2);
        long chatId = b.getLong();
        long userId = b.getLong();
        long deviceId = b.getLong();
        long created = b.getLong();
        int capsLevel = b.getShort() & 0xffff;
        int flags = b.get() & 0xff;
        byte[] ed = take(b, SpiderPq.ED25519_PUBLIC_BYTES);
        int preKeyId = b.getInt();
        long preKeyCreated = b.getLong();
        byte[] x = take(b, SpiderPq.X25519_BYTES);
        byte[] kem = take(b, SpiderPq.MLKEM_PUBLIC_BYTES);
        int signedLen = b.position();
        byte[] sig = take(b, SpiderPq.ED25519_SIGNATURE_BYTES);
        if (preKeyId <= 0 || capsLevel < CAPS_LEVEL_V2) {
            return null;
        }
        if (!SpiderPq.ed25519Verify(ed, SpiderControl.concat(LBL_ANNOUNCE, SpiderCodec.slice(raw, 0, signedLen)), sig)) {
            return null;
        }
        if (!SpiderPq.isValidX25519Public(x) || !SpiderPq.isValidMlKemPublic(kem)) {
            return null;
        }
        return new AnnounceV2(chatId, userId, deviceId, created, capsLevel, flags, ed, preKeyId, preKeyCreated, x, kem);
    }

    // ---- VOUCH_V2 (0x02 0x13) -------------------------------------------------------------------

    public static String buildVouchV2(long chatId, long userId, long deviceId, byte[] ed25519Pub, byte[] ed25519Priv,
                                      byte verdict, long targetUserId, long targetDeviceId, byte[] targetEd25519Pub,
                                      long created) {
        if (verdict != VERDICT_APPROVE && verdict != VERDICT_REJECT) {
            throw new IllegalArgumentException("bad verdict");
        }
        byte[] targetHash = identityHash(targetUserId, targetDeviceId, targetEd25519Pub);
        ByteBuffer b = ByteBuffer.allocate(VOUCH_V2_BYTES);
        b.put(SpiderCodec.CONTROL).put(TYPE_VOUCH_V2);
        b.putLong(chatId).putLong(userId).putLong(deviceId).put(ed25519Pub);
        b.put(verdict).putLong(targetUserId).putLong(targetDeviceId).put(targetHash).putLong(created);
        byte[] signed = SpiderCodec.slice(b.array(), 0, b.position());
        b.put(SpiderPq.ed25519Sign(ed25519Priv, SpiderControl.concat(LBL_VOUCH, signed)));
        return SpiderCodec.wrapBytes(b.array());
    }

    public static VouchV2 parseVouchV2(String wire) {
        return parseVouchV2Bytes(SpiderCodec.unwrapBytes(wire));
    }

    public static VouchV2 parseVouchV2Bytes(byte[] raw) {
        if (raw == null || raw.length != VOUCH_V2_BYTES
                || raw[0] != SpiderCodec.CONTROL || raw[1] != TYPE_VOUCH_V2) {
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
        int signedLen = b.position();
        byte[] sig = take(b, SpiderPq.ED25519_SIGNATURE_BYTES);
        if (verdict != VERDICT_APPROVE && verdict != VERDICT_REJECT) {
            return null;
        }
        if (!SpiderPq.ed25519Verify(ed, SpiderControl.concat(LBL_VOUCH, SpiderCodec.slice(raw, 0, signedLen)), sig)) {
            return null;
        }
        return new VouchV2(chatId, userId, deviceId, ed, verdict, targetUser, targetDevice, targetHash, created);
    }

    // ---- MEMBERS_V2 (0x02 0x14) -----------------------------------------------------------------

    public static String buildMembersV2(long chatId, long senderUserId, long senderDeviceId,
                                        byte[] senderEd25519Pub, byte[] senderEd25519Priv,
                                        byte[] epochId, List<Member> canonicalMembers) {
        byte[] mHash = computeMembersHash(canonicalMembers);
        int size = 2 + 8 + 8 + 8 + SpiderPq.ED25519_PUBLIC_BYTES + EPOCH_ID_BYTES + MEMBERS_HASH_BYTES
                + 2 + canonicalMembers.size() * MEMBER_ENTRY_BYTES + SpiderPq.ED25519_SIGNATURE_BYTES;
        ByteBuffer b = ByteBuffer.allocate(size);
        b.put(SpiderCodec.CONTROL).put(TYPE_MEMBERS_V2);
        b.putLong(chatId).putLong(senderUserId).putLong(senderDeviceId).put(senderEd25519Pub);
        b.put(epochId).put(mHash);
        b.putShort((short) canonicalMembers.size());
        for (Member m : canonicalMembers) {
            b.putLong(m.userId).putLong(m.deviceId).put(m.ed25519Pub);
        }
        byte[] signed = SpiderCodec.slice(b.array(), 0, b.position());
        b.put(SpiderPq.ed25519Sign(senderEd25519Priv, SpiderControl.concat(LBL_MEMBERS_PKT, signed)));
        return SpiderCodec.wrapBytes(b.array());
    }

    public static MembersV2 parseMembersV2(String wire) {
        return parseMembersV2Bytes(SpiderCodec.unwrapBytes(wire));
    }

    public static MembersV2 parseMembersV2Bytes(byte[] raw) {
        int minBytes = 2 + 8 + 8 + 8 + SpiderPq.ED25519_PUBLIC_BYTES + EPOCH_ID_BYTES + MEMBERS_HASH_BYTES + 2 + SpiderPq.ED25519_SIGNATURE_BYTES;
        if (raw == null || raw.length < minBytes || raw[0] != SpiderCodec.CONTROL || raw[1] != TYPE_MEMBERS_V2) {
            return null;
        }
        ByteBuffer b = ByteBuffer.wrap(raw, 2, raw.length - 2);
        long chatId = b.getLong();
        long senderUser = b.getLong();
        long senderDevice = b.getLong();
        byte[] senderEd = take(b, SpiderPq.ED25519_PUBLIC_BYTES);
        byte[] epochId = take(b, EPOCH_ID_BYTES);
        byte[] mHash = take(b, MEMBERS_HASH_BYTES);
        int count = b.getShort() & 0xffff;
        if (count == 0 || count > MAX_MEMBERS || raw.length != minBytes + count * MEMBER_ENTRY_BYTES) {
            return null;
        }
        List<Member> members = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            long uid = b.getLong();
            long did = b.getLong();
            byte[] ed = take(b, SpiderPq.ED25519_PUBLIC_BYTES);
            members.add(new Member(uid, did, ed));
        }
        int signedLen = b.position();
        byte[] sig = take(b, SpiderPq.ED25519_SIGNATURE_BYTES);
        if (!SpiderPq.ed25519Verify(senderEd, SpiderControl.concat(LBL_MEMBERS_PKT, SpiderCodec.slice(raw, 0, signedLen)), sig)) {
            return null;
        }
        if (!isCanonicalOrder(members) || !SpiderCrypto.constantTimeEquals(computeMembersHash(members), mHash)) {
            return null;
        }
        return new MembersV2(chatId, senderUser, senderDevice, senderEd, epochId, mHash, members);
    }

    // ---- KEYS_V2 (0x02 0x12) --------------------------------------------------------------------

    /**
     * Builds all packets needed to distribute a new v2 epoch ({@code MEMBERS_V2} if D &gt; 32,
     * followed by 1..N {@code KEYS_V2} parts).
     */
    public static List<String> buildKeysV2Packets(
            long chatId,
            long senderUserId,
            long senderDeviceId,
            byte[] senderEd25519Pub,
            byte[] senderEd25519Priv,
            int senderCapsLevel,
            int senderPreKeyId,
            long senderPreKeyCreated,
            byte[] senderX25519Pub,
            byte[] senderMlKemPub,
            int epochSeq,
            long epochCreated,
            byte[] epochSecret,
            List<Member> canonicalMembers,
            List<RecipientPreKey> recipients) {
        if (epochSeq <= 0 || epochSecret == null || epochSecret.length != SpiderCrypto.KEY_BYTES) {
            throw new IllegalArgumentException("bad epoch params");
        }
        byte[] mHash = computeMembersHash(canonicalMembers);
        byte[] epochId = computeEpochId(chatId, epochSeq, epochCreated, senderUserId, senderDeviceId, mHash, epochSecret);
        boolean inlineMembers = canonicalMembers.size() <= INLINE_MEMBERS_LIMIT;
        int maxPerMsg = inlineMembers ? MAX_ENTRIES_INLINE : MAX_ENTRIES_EXTERNAL;

        List<RecipientPreKey> valid = new ArrayList<>();
        for (RecipientPreKey r : recipients) {
            if (r != null && r.preKeyId > 0
                    && SpiderPq.isValidX25519Public(r.x25519Pub)
                    && SpiderPq.isValidMlKemPublic(r.mlkemPub)) {
                valid.add(r);
            }
        }
        List<String> out = new ArrayList<>();
        if (!inlineMembers) {
            out.add(buildMembersV2(chatId, senderUserId, senderDeviceId, senderEd25519Pub, senderEd25519Priv, epochId, canonicalMembers));
        }
        if (valid.isEmpty()) {
            return out;
        }
        int totalParts = (valid.size() + maxPerMsg - 1) / maxPerMsg;
        byte[] entryAad = SpiderControl.concat(LBL_ENTRY, epochId, mHash);

        for (int p = 0; p < totalParts; p++) {
            int from = p * maxPerMsg;
            int to = Math.min(valid.size(), from + maxPerMsg);
            List<RecipientPreKey> slice = valid.subList(from, to);

            SpiderPq.KeyPair eph = SpiderPq.x25519Generate();
            List<byte[]> entries = new ArrayList<>(slice.size());
            for (RecipientPreKey r : slice) {
                try {
                    byte[][] kem = SpiderPq.mlKemEncapsulate(r.mlkemPub);
                    byte[] ssX = SpiderPq.x25519(eph.privateKey, r.x25519Pub);
                    byte[] kek = deriveKekV2(kem[1], ssX, eph.publicKey, r.x25519Pub, kem[0],
                            chatId, senderUserId, senderDeviceId, r.userId, r.deviceId, r.preKeyId,
                            epochId, epochSeq, mHash);
                    byte[] wrapped = SpiderCrypto.aeadSeal(kek, ZERO_NONCE, epochSecret, entryAad);
                    Arrays.fill(ssX, (byte) 0);
                    Arrays.fill(kem[1], (byte) 0);
                    Arrays.fill(kek, (byte) 0);

                    ByteBuffer eb = ByteBuffer.allocate(KEYS_ENTRY_BYTES);
                    eb.putLong(r.userId).putLong(r.deviceId).putInt(r.preKeyId).put(kem[0]).put(wrapped);
                    entries.add(eb.array());
                } catch (Throwable ignore) {
                }
            }
            Arrays.fill(eph.privateKey, (byte) 0);
            if (entries.isEmpty()) {
                continue;
            }
            int inlineBytes = inlineMembers ? (2 + canonicalMembers.size() * MEMBER_ENTRY_BYTES) : 0;
            int totalBytes = 2 + 8 + 8 + 8 + SpiderPq.ED25519_PUBLIC_BYTES + 2
                    + 4 + 8 + SpiderPq.X25519_BYTES + SpiderPq.MLKEM_PUBLIC_BYTES
                    + 4 + 8 + EPOCH_ID_BYTES + MEMBERS_HASH_BYTES
                    + 1 + 1 + 1 + inlineBytes
                    + SpiderPq.X25519_BYTES + 1 + entries.size() * KEYS_ENTRY_BYTES
                    + SpiderPq.ED25519_SIGNATURE_BYTES;
            ByteBuffer b = ByteBuffer.allocate(totalBytes);
            b.put(SpiderCodec.CONTROL).put(TYPE_KEYS_V2);
            b.putLong(chatId).putLong(senderUserId).putLong(senderDeviceId).put(senderEd25519Pub);
            b.putShort((short) senderCapsLevel);
            b.putInt(senderPreKeyId).putLong(senderPreKeyCreated).put(senderX25519Pub).put(senderMlKemPub);
            b.putInt(epochSeq).putLong(epochCreated).put(epochId).put(mHash);
            b.put((byte) p).put((byte) totalParts).put((byte) (inlineMembers ? KEYS_FLAG_MEMBERS_INLINE : 0));
            if (inlineMembers) {
                b.putShort((short) canonicalMembers.size());
                for (Member m : canonicalMembers) {
                    b.putLong(m.userId).putLong(m.deviceId).put(m.ed25519Pub);
                }
            }
            b.put(eph.publicKey).put((byte) entries.size());
            for (byte[] entry : entries) {
                b.put(entry);
            }
            byte[] signed = SpiderCodec.slice(b.array(), 0, b.position());
            b.put(SpiderPq.ed25519Sign(senderEd25519Priv, SpiderControl.concat(LBL_KEYS, signed)));
            out.add(SpiderCodec.wrapBytes(b.array()));
        }
        return out;
    }

    public static KeysV2 parseKeysV2(String wire, long myUserId, long myDeviceId, PreKeyResolver resolver) {
        return parseKeysV2Bytes(SpiderCodec.unwrapBytes(wire), myUserId, myDeviceId, resolver);
    }

    public static KeysV2 parseKeysV2Bytes(byte[] raw, long myUserId, long myDeviceId, PreKeyResolver resolver) {
        int fixedHead = 2 + 8 + 8 + 8 + SpiderPq.ED25519_PUBLIC_BYTES + 2
                + 4 + 8 + SpiderPq.X25519_BYTES + SpiderPq.MLKEM_PUBLIC_BYTES
                + 4 + 8 + EPOCH_ID_BYTES + MEMBERS_HASH_BYTES + 3;
        if (raw == null || raw.length < fixedHead + SpiderPq.X25519_BYTES + 1 + SpiderPq.ED25519_SIGNATURE_BYTES
                || raw[0] != SpiderCodec.CONTROL || raw[1] != TYPE_KEYS_V2) {
            return null;
        }
        ByteBuffer b = ByteBuffer.wrap(raw, 2, raw.length - 2);
        long chatId = b.getLong();
        long senderUser = b.getLong();
        long senderDevice = b.getLong();
        byte[] senderEd = take(b, SpiderPq.ED25519_PUBLIC_BYTES);
        int senderCaps = b.getShort() & 0xffff;
        int senderPreKeyId = b.getInt();
        long senderPreKeyCreated = b.getLong();
        byte[] senderX = take(b, SpiderPq.X25519_BYTES);
        byte[] senderKem = take(b, SpiderPq.MLKEM_PUBLIC_BYTES);
        int epochSeq = b.getInt();
        long epochCreated = b.getLong();
        byte[] epochId = take(b, EPOCH_ID_BYTES);
        byte[] mHash = take(b, MEMBERS_HASH_BYTES);
        int partIndex = b.get() & 0xff;
        int partTotal = b.get() & 0xff;
        int flags = b.get() & 0xff;

        if (epochSeq <= 0 || senderPreKeyId <= 0 || senderCaps < CAPS_LEVEL_V2
                || partTotal == 0 || partIndex >= partTotal) {
            return null;
        }
        List<Member> inlineMembers = null;
        if ((flags & KEYS_FLAG_MEMBERS_INLINE) != 0) {
            if (b.remaining() < 2) {
                return null;
            }
            int mCount = b.getShort() & 0xffff;
            if (mCount == 0 || mCount > INLINE_MEMBERS_LIMIT || b.remaining() < mCount * MEMBER_ENTRY_BYTES + SpiderPq.X25519_BYTES + 1 + SpiderPq.ED25519_SIGNATURE_BYTES) {
                return null;
            }
            inlineMembers = new ArrayList<>(mCount);
            for (int i = 0; i < mCount; i++) {
                long uid = b.getLong();
                long did = b.getLong();
                byte[] ed = take(b, SpiderPq.ED25519_PUBLIC_BYTES);
                inlineMembers.add(new Member(uid, did, ed));
            }
        }
        if (b.remaining() < SpiderPq.X25519_BYTES + 1 + SpiderPq.ED25519_SIGNATURE_BYTES) {
            return null;
        }
        byte[] ephPub = take(b, SpiderPq.X25519_BYTES);
        int entryCount = b.get() & 0xff;
        int maxEntries = inlineMembers != null ? MAX_ENTRIES_INLINE : MAX_ENTRIES_EXTERNAL;
        if (entryCount == 0 || entryCount > maxEntries) {
            return null;
        }
        int expectedRemaining = entryCount * KEYS_ENTRY_BYTES + SpiderPq.ED25519_SIGNATURE_BYTES;
        if (b.remaining() != expectedRemaining) {
            return null;
        }
        int entriesPos = b.position();
        int signedLen = entriesPos + entryCount * KEYS_ENTRY_BYTES;
        byte[] sig = SpiderCodec.slice(raw, signedLen, SpiderPq.ED25519_SIGNATURE_BYTES);
        if (!SpiderPq.ed25519Verify(senderEd, SpiderControl.concat(LBL_KEYS, SpiderCodec.slice(raw, 0, signedLen)), sig)) {
            return null;
        }
        if (!SpiderPq.isValidX25519Public(senderX) || !SpiderPq.isValidMlKemPublic(senderKem)
                || !SpiderPq.isValidX25519Public(ephPub)) {
            return null;
        }
        if (inlineMembers != null) {
            if (!isCanonicalOrder(inlineMembers) || !SpiderCrypto.constantTimeEquals(computeMembersHash(inlineMembers), mHash)) {
                return null;
            }
        }

        KeysV2 res = new KeysV2(chatId, senderUser, senderDevice, senderEd, senderCaps,
                senderPreKeyId, senderPreKeyCreated, senderX, senderKem,
                epochSeq, epochCreated, epochId, mHash, partIndex, partTotal, inlineMembers);
        byte[] entryAad = SpiderControl.concat(LBL_ENTRY, epochId, mHash);

        for (int i = 0; i < entryCount; i++) {
            long rUid = b.getLong();
            long rDid = b.getLong();
            int rPreKeyId = b.getInt();
            byte[] ct = take(b, SpiderPq.MLKEM_CIPHERTEXT_BYTES);
            byte[] wrapped = take(b, SpiderCrypto.KEY_BYTES + SpiderCrypto.TAG_BYTES);
            res.recipients.add(new long[]{rUid, rDid, rPreKeyId});
            if (rUid == myUserId && rDid == myDeviceId && !res.myEntryFound) {
                res.myEntryFound = true;
                res.matchedPreKeyId = rPreKeyId;
                PreKeySecret pk = resolver == null ? null : resolver.resolve(rPreKeyId);
                if (pk != null) {
                    try {
                        byte[] ssKem = SpiderPq.mlKemDecapsulate(pk.mlkemPriv, ct);
                        byte[] ssX = SpiderPq.x25519(pk.x25519Priv, ephPub);
                        byte[] kek = deriveKekV2(ssKem, ssX, ephPub, pk.x25519Pub, ct,
                                chatId, senderUser, senderDevice, rUid, rDid, rPreKeyId,
                                epochId, epochSeq, mHash);
                        byte[] opened = SpiderCrypto.aeadOpen(kek, ZERO_NONCE, wrapped, entryAad);
                        Arrays.fill(ssKem, (byte) 0);
                        Arrays.fill(ssX, (byte) 0);
                        Arrays.fill(kek, (byte) 0);
                        if (opened != null && opened.length == SpiderCrypto.KEY_BYTES) {
                            byte[] expectedEpochId = computeEpochId(chatId, epochSeq, epochCreated, senderUser, senderDevice, mHash, opened);
                            if (SpiderCrypto.constantTimeEquals(expectedEpochId, epochId)) {
                                res.epochSecretForMe = opened;
                            } else {
                                Arrays.fill(opened, (byte) 0);
                            }
                        }
                    } catch (SpiderCrypto.AuthenticationException ignore) {
                    }
                }
            }
        }
        return res;
    }

    private static byte[] deriveKekV2(byte[] ssKem, byte[] ssX, byte[] ephPub, byte[] recipX, byte[] kemCt,
                                      long chatId, long senderUser, long senderDevice,
                                      long recipUser, long recipDevice, int recipPreKeyId,
                                      byte[] epochId, int epochSeq, byte[] membersHash) {
        byte[] ctHash = SpiderControl.sha256(kemCt);
        ByteBuffer info = ByteBuffer.allocate(LBL_KEK.length + 32 + 32 + 32 + 8 * 5 + 4 + EPOCH_ID_BYTES + 4 + MEMBERS_HASH_BYTES);
        info.put(LBL_KEK)
                .put(ephPub)
                .put(recipX)
                .put(ctHash)
                .putLong(chatId)
                .putLong(senderUser)
                .putLong(senderDevice)
                .putLong(recipUser)
                .putLong(recipDevice)
                .putInt(recipPreKeyId)
                .put(epochId)
                .putInt(epochSeq)
                .put(membersHash);
        return SpiderCrypto.hkdf(SpiderControl.concat(ssKem, ssX), null, info.array(), SpiderCrypto.KEY_BYTES);
    }

    // ---- MSG_V2 (0x03) + Ed25519 signature + v2Auth ---------------------------------------------

    public static SealedMessage sealMessageV2(
            byte[] msgKey,
            byte[] senderEd25519Priv,
            byte context,
            long chatId,
            byte[] epochId,
            int epochSeq,
            byte[] membersHash,
            Member sender,
            int senderIdx,
            int msgIndex,
            byte[] body,
            boolean isMedia,
            boolean canPack,
            byte[] explicitMsgRand) {
        if (msgKey == null || msgKey.length != SpiderCrypto.KEY_BYTES) {
            throw new IllegalArgumentException("bad msgKey");
        }
        if (body == null || body.length > SpiderCodec.MAX_BODY_BYTES) {
            throw new IllegalArgumentException("bad body");
        }
        if (msgIndex < 0 || msgIndex >= MAX_CHAIN_INDEX) {
            throw new IllegalArgumentException("msgIndex out of bounds");
        }
        byte[] msgRand = explicitMsgRand != null ? explicitMsgRand.clone() : SpiderCrypto.randomBytes(MSG_RAND_BYTES);
        if (msgRand.length != MSG_RAND_BYTES) {
            throw new IllegalArgumentException("bad msgRand");
        }

        byte semanticFlags = (byte) (isMedia ? FLAG_MEDIA : 0);
        byte[] sigInput = buildSigInput(context, chatId, epochId, epochSeq, membersHash,
                sender.userId, sender.deviceId, senderIdx, msgIndex, semanticFlags, msgRand, body);
        byte[] signature = SpiderPq.ed25519Sign(senderEd25519Priv, sigInput);

        int flags = isMedia ? FLAG_MEDIA : 0;
        byte[] payload = body;
        byte[] compressed = deflateRaw(body);
        if (compressed != null && compressed.length < payload.length) {
            flags |= FLAG_DEFLATE;
            payload = compressed;
        }
        if (canPack && body.length >= 32) {
            byte[] packed = SpiderPack.pack(body);
            if (packed != null && packed.length < payload.length) {
                flags = (flags & ~FLAG_DEFLATE) | FLAG_PACKED;
                payload = packed;
            }
        }

        int coreLen = 1 + MSG_RAND_BYTES + 4 + payload.length + SpiderPq.ED25519_SIGNATURE_BYTES;
        int paddedLen = SpiderCodec.paddedSize(coreLen);
        ByteBuffer pt = ByteBuffer.allocate(paddedLen);
        pt.put((byte) flags);
        pt.put(msgRand);
        pt.putInt(payload.length);
        pt.put(payload);
        pt.put(signature);

        byte[] header = buildMsgHeader(epochId, senderIdx, msgIndex);
        byte[] aad = buildMsgAad(header, context, chatId, epochSeq, membersHash, sender);
        byte[] sealed = SpiderCrypto.aeadSeal(msgKey, ZERO_NONCE, pt.array(), aad);

        byte[] raw = new byte[header.length + sealed.length];
        System.arraycopy(header, 0, raw, 0, header.length);
        System.arraycopy(sealed, 0, raw, header.length, sealed.length);
        String wire = SpiderCodec.wrapBytes(raw);
        byte[] wireId = SpiderRelayCodec.wireIdBytes(wire);
        byte[] v2Auth = packV2Auth(context, epochId, epochSeq, membersHash, sender.deviceId, senderIdx, msgIndex,
                semanticFlags, msgRand, sender.ed25519Pub, signature);
        return new SealedMessage(wire, raw, wireId, v2Auth, msgRand);
    }

    public static ParsedMessageV2 parseMessageV2(String wire) {
        return parseMessageV2Bytes(SpiderCodec.unwrapBytes(wire));
    }

    public static ParsedMessageV2 parseMessageV2Bytes(byte[] raw) {
        if (raw == null || raw.length < MSG_HEADER_BYTES + SpiderCrypto.TAG_BYTES + 1 + MSG_RAND_BYTES + 4 + SpiderPq.ED25519_SIGNATURE_BYTES
                || raw[0] != VERSION_MSG_V2) {
            return null;
        }
        byte[] header = SpiderCodec.slice(raw, 0, MSG_HEADER_BYTES);
        ByteBuffer b = ByteBuffer.wrap(header, 1, MSG_HEADER_BYTES - 1);
        byte[] epochId = take(b, EPOCH_ID_BYTES);
        int senderIdx = b.getShort() & 0xffff;
        int msgIndex = b.getInt();
        if (msgIndex < 0 || msgIndex >= MAX_CHAIN_INDEX) {
            return null;
        }
        byte[] sealed = SpiderCodec.slice(raw, MSG_HEADER_BYTES, raw.length - MSG_HEADER_BYTES);
        return new ParsedMessageV2(epochId, senderIdx, msgIndex, header, sealed);
    }

    /**
     * Opens a v2 message and verifies both AES-256-GCM-SIV and the inner Ed25519 author signature.
     * Distinguishes AEAD/format failure ({@link OpenStatus#DECRYPT_FAILED}) from a forged author
     * signature ({@link OpenStatus#INVALID_SIGNATURE}) so callers never burn a victim's ratchet key
     * on an insider forgery.
     */
    public static OpenedMessageV2 openMessageV2(
            ParsedMessageV2 parsed,
            byte[] msgKey,
            byte expectedContext,
            long expectedChatId,
            int epochSeq,
            byte[] membersHash,
            Member sender) {
        if (parsed == null || msgKey == null || msgKey.length != SpiderCrypto.KEY_BYTES || sender == null) {
            return OpenedMessageV2.decryptFailed();
        }
        byte[] aad = buildMsgAad(parsed.header, expectedContext, expectedChatId, epochSeq, membersHash, sender);
        byte[] plain;
        try {
            plain = SpiderCrypto.aeadOpen(msgKey, ZERO_NONCE, parsed.sealed, aad);
        } catch (SpiderCrypto.AuthenticationException e) {
            return OpenedMessageV2.decryptFailed();
        }
        int minPlain = 1 + MSG_RAND_BYTES + 4 + SpiderPq.ED25519_SIGNATURE_BYTES;
        if (plain.length < minPlain) {
            return OpenedMessageV2.decryptFailed();
        }
        int flags = plain[0] & 0xff;
        if ((flags & ~(FLAG_DEFLATE | FLAG_MEDIA | FLAG_PACKED)) != 0
                || ((flags & FLAG_DEFLATE) != 0 && (flags & FLAG_PACKED) != 0)) {
            return OpenedMessageV2.decryptFailed();
        }
        byte[] msgRand = SpiderCodec.slice(plain, 1, MSG_RAND_BYTES);
        int payloadLen = ByteBuffer.wrap(plain, 1 + MSG_RAND_BYTES, 4).getInt();
        int payloadStart = 1 + MSG_RAND_BYTES + 4;
        if (payloadLen < 0 || payloadStart + payloadLen + SpiderPq.ED25519_SIGNATURE_BYTES > plain.length) {
            return OpenedMessageV2.decryptFailed();
        }
        byte[] payload = SpiderCodec.slice(plain, payloadStart, payloadLen);
        byte[] sig = SpiderCodec.slice(plain, payloadStart + payloadLen, SpiderPq.ED25519_SIGNATURE_BYTES);
        // Remaining padding bytes must be zero
        for (int i = payloadStart + payloadLen + SpiderPq.ED25519_SIGNATURE_BYTES; i < plain.length; i++) {
            if (plain[i] != 0) {
                return OpenedMessageV2.decryptFailed();
            }
        }

        byte[] body;
        if ((flags & FLAG_PACKED) != 0) {
            body = SpiderPack.unpack(payload, SpiderCodec.MAX_BODY_BYTES);
            if (body == null) {
                return OpenedMessageV2.decryptFailed();
            }
        } else if ((flags & FLAG_DEFLATE) != 0) {
            body = inflateRaw(payload, SpiderCodec.MAX_BODY_BYTES);
            if (body == null) {
                return OpenedMessageV2.decryptFailed();
            }
        } else {
            body = payload;
        }
        if (body.length > SpiderCodec.MAX_BODY_BYTES) {
            return OpenedMessageV2.decryptFailed();
        }

        boolean isMedia = (flags & FLAG_MEDIA) != 0;
        byte semanticFlags = (byte) (isMedia ? FLAG_MEDIA : 0);
        byte[] sigInput = buildSigInput(expectedContext, expectedChatId, parsed.epochId, epochSeq, membersHash,
                sender.userId, sender.deviceId, parsed.senderIdx, parsed.msgIndex, semanticFlags, msgRand, body);
        if (!SpiderPq.ed25519Verify(sender.ed25519Pub, sigInput, sig)) {
            return OpenedMessageV2.invalidSignature();
        }
        byte[] v2Auth = packV2Auth(expectedContext, parsed.epochId, epochSeq, membersHash,
                sender.deviceId, parsed.senderIdx, parsed.msgIndex, semanticFlags, msgRand, sender.ed25519Pub, sig);
        return OpenedMessageV2.ok(body, isMedia, v2Auth, msgRand);
    }

    public enum V2AuthVerifyStatus {
        VERIFIED_PINNED,
        UNVERIFIED_UNKNOWN_DEVICE,
        INVALID
    }

    public static final class V2AuthVerifyResult {
        public final V2AuthVerifyStatus status;
        public final long senderDeviceId;
        public final byte[] senderEd25519;
        public final byte[] epochId;
        public final int epochSeq;
        public final int senderIdx;
        public final int msgIndex;

        public V2AuthVerifyResult(V2AuthVerifyStatus status, long senderDeviceId, byte[] senderEd25519,
                                  byte[] epochId, int epochSeq, int senderIdx, int msgIndex) {
            this.status = status;
            this.senderDeviceId = senderDeviceId;
            this.senderEd25519 = senderEd25519;
            this.epochId = epochId;
            this.epochSeq = epochSeq;
            this.senderIdx = senderIdx;
            this.msgIndex = msgIndex;
        }

        public static V2AuthVerifyResult invalid() {
            return new V2AuthVerifyResult(V2AuthVerifyStatus.INVALID, 0L, null, null, 0, -1, -1);
        }
    }

    public static long extractV2AuthDeviceId(byte[] v2Auth) {
        if (v2Auth == null || v2Auth.length != V2_AUTH_BYTES || v2Auth[0] != V2_AUTH_VERSION) {
            return -1L;
        }
        int off = 1 + 1 + EPOCH_ID_BYTES + 4 + MEMBERS_HASH_BYTES;
        return ByteBuffer.wrap(v2Auth, off, 8).getLong();
    }

    /**
     * Verifies an archived message's Ed25519 signature against an externally pinned sender public key.
     * Passing null for expectedSenderEd25519 can never produce VERIFIED_PINNED (only UNVERIFIED_UNKNOWN_DEVICE or INVALID).
     */
    public static V2AuthVerifyResult verifyV2Auth(long chatId, long senderUserId, byte[] body, boolean isMedia,
                                                  byte[] v2Auth, byte[] expectedSenderEd25519) {
        if (body == null || v2Auth == null || v2Auth.length != V2_AUTH_BYTES || v2Auth[0] != V2_AUTH_VERSION) {
            return V2AuthVerifyResult.invalid();
        }
        ByteBuffer b = ByteBuffer.wrap(v2Auth, 1, v2Auth.length - 1);
        byte context = b.get();
        byte[] epochId = take(b, EPOCH_ID_BYTES);
        int epochSeq = b.getInt();
        byte[] membersHash = take(b, MEMBERS_HASH_BYTES);
        long senderDeviceId = b.getLong();
        int senderIdx = b.getShort() & 0xffff;
        int msgIndex = b.getInt();
        byte semanticFlags = b.get();
        byte[] msgRand = take(b, MSG_RAND_BYTES);
        byte[] senderEd25519 = take(b, SpiderPq.ED25519_PUBLIC_BYTES);
        byte[] signature = take(b, SpiderPq.ED25519_SIGNATURE_BYTES);
        byte expectedSemantic = (byte) (isMedia ? FLAG_MEDIA : 0);
        if (semanticFlags != expectedSemantic) {
            return V2AuthVerifyResult.invalid();
        }
        if (expectedSenderEd25519 != null && !Arrays.equals(senderEd25519, expectedSenderEd25519)) {
            return V2AuthVerifyResult.invalid();
        }
        byte[] sigInput = buildSigInput(context, chatId, epochId, epochSeq, membersHash,
                senderUserId, senderDeviceId, senderIdx, msgIndex, semanticFlags, msgRand, body);
        if (!SpiderPq.ed25519Verify(senderEd25519, sigInput, signature)) {
            return V2AuthVerifyResult.invalid();
        }
        V2AuthVerifyStatus status = expectedSenderEd25519 != null
                ? V2AuthVerifyStatus.VERIFIED_PINNED
                : V2AuthVerifyStatus.UNVERIFIED_UNKNOWN_DEVICE;
        return new V2AuthVerifyResult(status, senderDeviceId, senderEd25519, epochId, epochSeq, senderIdx, msgIndex);
    }

    /** Exact UTF-16 wire length a v2 message with {@code body} produces (for caption/parts splitting). */
    public static int wireLengthV2(byte[] body, boolean isMedia, boolean canPack) {
        byte[] payload = body;
        byte[] compressed = deflateRaw(body);
        if (compressed != null && compressed.length < payload.length) {
            payload = compressed;
        }
        if (canPack && body.length >= 32) {
            byte[] packed = SpiderPack.pack(body);
            if (packed != null && packed.length < payload.length) {
                payload = packed;
            }
        }
        int coreLen = 1 + MSG_RAND_BYTES + 4 + payload.length + SpiderPq.ED25519_SIGNATURE_BYTES;
        int rawBytes = MSG_HEADER_BYTES + SpiderCodec.paddedSize(coreLen) + SpiderCrypto.TAG_BYTES + 1;
        return SpiderCodec.MARKER.length() + (rawBytes * 8 + 13) / 14;
    }

    // ---- SERVICE_V2 (0x04) for drafts and group voice calls -------------------------------------

    public static String sealServiceV2(byte[] svcKey, byte subtype, byte[] epochId, long scopeId, long senderId,
                                       byte[] body, boolean canPack, byte[] explicitNonce) {
        if (svcKey == null || svcKey.length != SpiderCrypto.KEY_BYTES
                || epochId == null || epochId.length != EPOCH_ID_BYTES
                || body == null || body.length > 65000) {
            throw new IllegalArgumentException("bad service v2 params");
        }
        byte[] nonce = explicitNonce != null ? explicitNonce.clone() : SpiderCrypto.randomBytes(SpiderCrypto.NONCE_BYTES);
        int flags = 0;
        byte[] payload = body;
        byte[] compressed = deflateRaw(body);
        if (compressed != null && compressed.length < payload.length) {
            flags |= FLAG_DEFLATE;
            payload = compressed;
        }
        if (canPack && body.length >= 32) {
            byte[] packed = SpiderPack.pack(body);
            if (packed != null && packed.length < payload.length) {
                flags = (flags & ~FLAG_DEFLATE) | FLAG_PACKED;
                payload = packed;
            }
        }
        if (payload.length > 65535) {
            throw new IllegalArgumentException("service payload too large");
        }
        int paddedLen = SpiderCodec.paddedSize(3 + payload.length);
        ByteBuffer pt = ByteBuffer.allocate(paddedLen);
        pt.put((byte) flags).putShort((short) payload.length).put(payload);

        ByteBuffer hb = ByteBuffer.allocate(SVC_HEADER_BYTES);
        hb.put(VERSION_SVC_V2).put(subtype).put(epochId).put(nonce);
        byte[] header = hb.array();
        byte[] aad = buildSvcAad(header, scopeId, senderId);
        byte[] sealed = SpiderCrypto.aeadSeal(svcKey, nonce, pt.array(), aad);
        return SpiderCodec.wrapBytes(SpiderControl.concat(header, sealed));
    }

    public static byte[] openServiceV2(String wire, byte[] svcKey, byte expectedSubtype,
                                       byte[] expectedEpochId, long expectedScopeId, long expectedSenderId) {
        byte[] raw = SpiderCodec.unwrapBytes(wire);
        if (raw == null || raw.length < SVC_HEADER_BYTES + SpiderCrypto.TAG_BYTES + 3
                || raw[0] != VERSION_SVC_V2 || raw[1] != expectedSubtype) {
            return null;
        }
        byte[] header = SpiderCodec.slice(raw, 0, SVC_HEADER_BYTES);
        byte[] epochId = SpiderCodec.slice(header, 2, EPOCH_ID_BYTES);
        if (!SpiderCrypto.constantTimeEquals(epochId, expectedEpochId)) {
            return null;
        }
        byte[] nonce = SpiderCodec.slice(header, 2 + EPOCH_ID_BYTES, SpiderCrypto.NONCE_BYTES);
        byte[] sealed = SpiderCodec.slice(raw, SVC_HEADER_BYTES, raw.length - SVC_HEADER_BYTES);
        byte[] plain;
        try {
            plain = SpiderCrypto.aeadOpen(svcKey, nonce, sealed, buildSvcAad(header, expectedScopeId, expectedSenderId));
        } catch (SpiderCrypto.AuthenticationException e) {
            return null;
        }
        if (plain.length < 3) {
            return null;
        }
        int flags = plain[0] & 0xff;
        if ((flags & ~(FLAG_DEFLATE | FLAG_PACKED)) != 0 || ((flags & FLAG_DEFLATE) != 0 && (flags & FLAG_PACKED) != 0)) {
            return null;
        }
        int payloadLen = ((plain[1] & 0xff) << 8) | (plain[2] & 0xff);
        if (3 + payloadLen > plain.length) {
            return null;
        }
        for (int i = 3 + payloadLen; i < plain.length; i++) {
            if (plain[i] != 0) {
                return null;
            }
        }
        byte[] payload = SpiderCodec.slice(plain, 3, payloadLen);
        if ((flags & FLAG_PACKED) != 0) {
            return SpiderPack.unpack(payload, 65535);
        }
        if ((flags & FLAG_DEFLATE) != 0) {
            return inflateRaw(payload, 65535);
        }
        return payload;
    }

    public static byte[] peekServiceEpochId(String wire) {
        byte[] raw = SpiderCodec.unwrapBytes(wire);
        if (raw == null || raw.length < SVC_HEADER_BYTES || raw[0] != VERSION_SVC_V2) {
            return null;
        }
        return SpiderCodec.slice(raw, 2, EPOCH_ID_BYTES);
    }

    /** True if {@code wire} is a v2 control packet ({@code 0x02 0x11..0x14}) with valid outer framing. */
    public static boolean isV2Control(String wire) {
        byte[] raw = SpiderCodec.unwrapBytes(wire);
        if (raw == null || raw.length < 2 || raw[0] != SpiderCodec.CONTROL) {
            return false;
        }
        byte t = raw[1];
        return t == TYPE_ANNOUNCE_V2 || t == TYPE_KEYS_V2 || t == TYPE_VOUCH_V2 || t == TYPE_MEMBERS_V2;
    }

    /** Exact wire length (in UTF-16 chars) of a v2 service message (draft / call) carrying {@code body}. */
    public static int serviceWireLengthV2(byte[] body, boolean canPack) {
        if (body == null) {
            return Integer.MAX_VALUE;
        }
        int bestLen = body.length;
        byte[] compressed = deflateRaw(body);
        if (compressed != null && compressed.length < bestLen) {
            bestLen = compressed.length;
        }
        if (canPack && body.length >= 32) {
            byte[] packed = SpiderPack.pack(body);
            if (packed != null && packed.length < bestLen) {
                bestLen = packed.length;
            }
        }
        int rawBytes = SVC_HEADER_BYTES + SpiderCodec.paddedSize(3 + bestLen) + SpiderCrypto.TAG_BYTES;
        return SpiderCodec.MARKER.length() + ((rawBytes * 8 + 13) / 14);
    }

    // ---- Internal builders & compression helpers ------------------------------------------------

    private static byte[] buildMsgHeader(byte[] epochId, int senderIdx, int msgIndex) {
        ByteBuffer b = ByteBuffer.allocate(MSG_HEADER_BYTES);
        b.put(VERSION_MSG_V2).put(epochId).putShort((short) senderIdx).putInt(msgIndex);
        return b.array();
    }

    private static byte[] buildMsgAad(byte[] header, byte context, long chatId, int epochSeq,
                                      byte[] membersHash, Member sender) {
        ByteBuffer b = ByteBuffer.allocate(LBL_MSG_KEY.length + MSG_HEADER_BYTES + 1 + 8 + 4 + MEMBERS_HASH_BYTES
                + 8 + 8 + SpiderPq.ED25519_PUBLIC_BYTES);
        b.put(LBL_MSG_KEY)
                .put(header)
                .put(context)
                .putLong(chatId)
                .putInt(epochSeq)
                .put(membersHash)
                .putLong(sender.userId)
                .putLong(sender.deviceId)
                .put(sender.ed25519Pub);
        return b.array();
    }

    private static byte[] buildSigInput(byte context, long chatId, byte[] epochId, int epochSeq, byte[] membersHash,
                                        long senderUserId, long senderDeviceId, int senderIdx, int msgIndex,
                                        byte semanticFlags, byte[] msgRand, byte[] body) {
        ByteBuffer b = ByteBuffer.allocate(LBL_SIG.length + 1 + 8 + EPOCH_ID_BYTES + 4 + MEMBERS_HASH_BYTES
                + 8 + 8 + 2 + 4 + 1 + MSG_RAND_BYTES + 4 + body.length);
        b.put(LBL_SIG)
                .put(context)
                .putLong(chatId)
                .put(epochId)
                .putInt(epochSeq)
                .put(membersHash)
                .putLong(senderUserId)
                .putLong(senderDeviceId)
                .putShort((short) senderIdx)
                .putInt(msgIndex)
                .put(semanticFlags)
                .put(msgRand)
                .putInt(body.length)
                .put(body);
        return b.array();
    }

    private static byte[] packV2Auth(byte context, byte[] epochId, int epochSeq, byte[] membersHash,
                                     long senderDeviceId, int senderIdx, int msgIndex, byte semanticFlags,
                                     byte[] msgRand, byte[] senderEd25519, byte[] signature) {
        ByteBuffer b = ByteBuffer.allocate(V2_AUTH_BYTES);
        b.put(V2_AUTH_VERSION)
                .put(context)
                .put(epochId)
                .putInt(epochSeq)
                .put(membersHash)
                .putLong(senderDeviceId)
                .putShort((short) senderIdx)
                .putInt(msgIndex)
                .put(semanticFlags)
                .put(msgRand)
                .put(senderEd25519)
                .put(signature);
        return b.array();
    }

    private static byte[] buildSvcAad(byte[] header, long scopeId, long senderId) {
        ByteBuffer b = ByteBuffer.allocate(LBL_SVC.length + SVC_HEADER_BYTES + 8 + 8);
        b.put(LBL_SVC).put(header).putLong(scopeId).putLong(senderId);
        return b.array();
    }

    private static byte[] deflateRaw(byte[] input) {
        if (input.length < 32) {
            return null;
        }
        Deflater d = new Deflater(Deflater.BEST_COMPRESSION, true);
        try {
            d.setInput(input);
            d.finish();
            ByteArrayOutputStream out = new ByteArrayOutputStream(input.length);
            byte[] buf = new byte[1024];
            while (!d.finished()) {
                int n = d.deflate(buf);
                if (n <= 0) {
                    break;
                }
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        } finally {
            d.end();
        }
    }

    private static byte[] inflateRaw(byte[] input, int maxSize) {
        Inflater inf = new Inflater(true);
        try {
            inf.setInput(input);
            ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(maxSize, input.length * 2 + 32));
            byte[] buf = new byte[1024];
            int total = 0;
            while (!inf.finished()) {
                int n = inf.inflate(buf);
                if (n == 0) {
                    if (inf.needsInput() || inf.needsDictionary()) {
                        return null;
                    }
                    break;
                }
                total += n;
                if (total > maxSize) {
                    return null;
                }
                out.write(buf, 0, n);
            }
            return inf.finished() ? out.toByteArray() : null;
        } catch (DataFormatException e) {
            return null;
        } finally {
            inf.end();
        }
    }

    private static byte[] take(ByteBuffer b, int n) {
        byte[] out = new byte[n];
        b.get(out);
        return out;
    }

    private static byte[] ascii(String s) {
        return s.getBytes(StandardCharsets.US_ASCII);
    }

    public static int compareEpochIdUnsigned(byte[] a, byte[] b) {
        for (int i = 0; i < EPOCH_ID_BYTES; i++) {
            int d = (a[i] & 0xff) - (b[i] & 0xff);
            if (d != 0) {
                return d;
            }
        }
        return 0;
    }
}
