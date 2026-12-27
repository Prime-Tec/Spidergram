/*
 * Spidergram: encrypted archive transfer to own new device (A2) using hybrid X25519 + ML-KEM-768
 * and Ed25519 sender signature. Pure Java, byte-identical to Desktop historyTransfer.ts.
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.InflaterInputStream;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Seals a set of {@link SpiderArchiveCodec.Record} entries from one of the owner's old devices
 * specifically to the public keys ({@code X25519 + ML-KEM-768}) of the owner's new device.
 *
 * <pre>
 * Header (65 bytes):
 *   magic("SPHT", 4) || version(1)=1 || kind(1)=1(own_device) | 2(admin_30d_v2)
 *   || dialogId(8) || senderUid(8) || senderDeviceId(8) || targetUid(8) || targetDeviceId(8)
 *   || createdAt(8) || nonce(12)
 * Hybrid key encapsulation:
 *   ephX25519Pub(32) || mlkemCt(1088) || wrappedTransferKey(48)
 *   kek = HKDF(ssKem || ssX, info = "spidergram/history-kek/1" || header || ephX25519Pub || targetX25519 || mlkemCt)
 *   wrappedTransferKey = AES-256-GCM-SIV(kek, zeroNonce, transferKey(32), "spidergram/history-wrap/1")
 * Payload:
 *   cipherLen(4) || AES-256-GCM(transferKey, nonce, deflate(count(4) || (len(4) || packedRecord)*), aad = header)
 * Signature:
 *   sig(64) = Ed25519(senderPrivate, "spidergram/history-transfer/1" || packet_without_sig)
 * </pre>
 */
public final class SpiderHistoryTransfer {

    public static final byte[] MAGIC = new byte[]{'S', 'P', 'H', 'T'};
    public static final byte VERSION = 1;
    public static final byte KIND_OWN_DEVICE = 1;
    /** Reserved for Release B admin 30-day group history transfer. */
    public static final byte KIND_ADMIN_GROUP = 2;

    private static final int HEADER_BYTES = 4 + 1 + 1 + 8 + 8 + 8 + 8 + 8 + 8 + 12; // 66 bytes
    private static final byte[] KEK_LABEL = "spidergram/history-kek/1".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] WRAP_LABEL = "spidergram/history-wrap/1".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] SIG_LABEL = "spidergram/history-transfer/1".getBytes(StandardCharsets.US_ASCII);

    private SpiderHistoryTransfer() {
    }

    public static final class OpenedTransfer {
        public byte kind;
        public long dialogId;
        public long senderUid;
        public long senderDeviceId;
        public long targetUid;
        public long targetDeviceId;
        public long createdAt;
        public List<SpiderArchiveCodec.Record> records = new ArrayList<>();
    }

    /**
     * Seals archive records strictly for the owner's own new device ({@code target.userId == sender.bundle.userId}).
     * Throws {@link IllegalArgumentException} if someone attempts to send private history to another user.
     */
    public static byte[] sealForOwnDevice(
            SpiderControl.Identity sender,
            SpiderControl.Bundle target,
            long dialogId,
            List<SpiderArchiveCodec.Record> records,
            long createdAt
    ) throws IOException {
        if (sender == null || target == null) {
            throw new IllegalArgumentException("sender/target null");
        }
        if (sender.bundle.userId != target.userId) {
            throw new IllegalArgumentException("own-device transfer only allowed for same userId");
        }
        if (sender.bundle.deviceId == target.deviceId) {
            throw new IllegalArgumentException("cannot transfer to self");
        }
        return sealInternal(KIND_OWN_DEVICE, sender, target, dialogId, records, createdAt);
    }

    /**
     * Release B: admin explicit 30-day group history transfer ({@link #KIND_ADMIN_GROUP}).
     * Only allowed for groups ({@code dialogId < 0}); filters strictly to records belonging to {@code dialogId}.
     */
    public static byte[] sealForAdminGroup(
            SpiderControl.Identity sender,
            SpiderControl.Bundle target,
            long dialogId,
            List<SpiderArchiveCodec.Record> records,
            long createdAt
    ) throws IOException {
        if (sender == null || target == null) {
            throw new IllegalArgumentException("sender/target null");
        }
        if (dialogId >= 0) {
            throw new IllegalArgumentException("admin group transfer only allowed for groups");
        }
        if (sender.bundle.userId == target.userId && sender.bundle.deviceId == target.deviceId) {
            throw new IllegalArgumentException("cannot transfer to self");
        }
        List<SpiderArchiveCodec.Record> filtered = new ArrayList<>();
        if (records != null) {
            for (SpiderArchiveCodec.Record r : records) {
                if (r != null && r.dialogId == dialogId && r.body != null) {
                    filtered.add(r);
                }
            }
        }
        return sealInternal(KIND_ADMIN_GROUP, sender, target, dialogId, filtered, createdAt);
    }

    private static byte[] sealInternal(
            byte kind,
            SpiderControl.Identity sender,
            SpiderControl.Bundle target,
            long dialogId,
            List<SpiderArchiveCodec.Record> records,
            long createdAt
    ) throws IOException {
        byte[] nonce = SpiderCrypto.randomBytes(12);
        ByteBuffer hb = ByteBuffer.allocate(HEADER_BYTES);
        hb.put(MAGIC);
        hb.put(VERSION);
        hb.put(kind);
        hb.putLong(dialogId);
        hb.putLong(sender.bundle.userId);
        hb.putLong(sender.bundle.deviceId);
        hb.putLong(target.userId);
        hb.putLong(target.deviceId);
        hb.putLong(createdAt);
        hb.put(nonce);
        byte[] header = hb.array();

        byte[] transferKey = SpiderCrypto.randomBytes(SpiderCrypto.KEY_BYTES);
        SpiderPq.KeyPair eph = SpiderPq.x25519Generate();
        byte[] ephPriv = eph.privateKey;
        byte[] ephPub = eph.publicKey;
        byte[][] encap = SpiderPq.mlKemEncapsulate(target.mlkem);
        byte[] kemCt = encap[0];
        byte[] kemSs = encap[1];
        byte[] ssX;
        byte[] cipherBody;
        byte[] kek;
        byte[] wrappedKey;
        try {
            ssX = SpiderPq.x25519(ephPriv, target.x25519);
            kek = deriveKek(kemSs, ssX, header, ephPub, target.x25519, kemCt);
            wrappedKey = SpiderCrypto.aeadSeal(kek, new byte[SpiderCrypto.NONCE_BYTES], transferKey, WRAP_LABEL);

            byte[] plainList = encodeRecordsList(records);
            byte[] deflated = deflateZlib(plainList);
            cipherBody = gcm(Cipher.ENCRYPT_MODE, transferKey, nonce, header, deflated);
        } catch (GeneralSecurityException | SpiderCrypto.AuthenticationException e) {
            throw new IOException("history transfer crypto failure", e);
        } finally {
            Arrays.fill(transferKey, (byte) 0);
            Arrays.fill(ephPriv, (byte) 0);
            Arrays.fill(kemSs, (byte) 0);
        }
        Arrays.fill(ssX, (byte) 0);
        Arrays.fill(kek, (byte) 0);

        int unsignedLen = HEADER_BYTES + SpiderPq.X25519_BYTES + kemCt.length + wrappedKey.length + 4 + cipherBody.length;
        ByteBuffer pkt = ByteBuffer.allocate(unsignedLen + SpiderPq.ED25519_SIGNATURE_BYTES);
        pkt.put(header);
        pkt.put(ephPub);
        pkt.put(kemCt);
        pkt.put(wrappedKey);
        pkt.putInt(cipherBody.length);
        pkt.put(cipherBody);
        byte[] unsignedBytes = SpiderCodec.slice(pkt.array(), 0, unsignedLen);
        byte[] sig = SpiderPq.ed25519Sign(sender.ed25519Private, SpiderControl.concat(SIG_LABEL, unsignedBytes));
        pkt.put(sig);
        return pkt.array();
    }

    /**
     * Verifies and opens a history transfer packet addressed to {@code recipient}.
     * For {@link #KIND_OWN_DEVICE}, enforces {@code senderUid == recipient.bundle.userId} and verifies
     * the Ed25519 signature against {@code trustedSenderBundle}. Returns null if any check fails.
     */
    public static OpenedTransfer open(
            byte[] packet,
            SpiderControl.Identity recipient,
            SpiderControl.Bundle trustedSenderBundle
    ) {
        if (packet == null || recipient == null || trustedSenderBundle == null) {
            return null;
        }
        int minLen = HEADER_BYTES + SpiderPq.X25519_BYTES + SpiderPq.MLKEM_CIPHERTEXT_BYTES
                + SpiderCrypto.KEY_BYTES + SpiderCrypto.TAG_BYTES + 4 + SpiderCrypto.TAG_BYTES + SpiderPq.ED25519_SIGNATURE_BYTES;
        if (packet.length < minLen) {
            return null;
        }
        try {
            int unsignedLen = packet.length - SpiderPq.ED25519_SIGNATURE_BYTES;
            byte[] unsignedBytes = SpiderCodec.slice(packet, 0, unsignedLen);
            byte[] sig = SpiderCodec.slice(packet, unsignedLen, SpiderPq.ED25519_SIGNATURE_BYTES);
            if (!SpiderPq.ed25519Verify(trustedSenderBundle.ed25519, SpiderControl.concat(SIG_LABEL, unsignedBytes), sig)) {
                return null;
            }
            ByteBuffer b = ByteBuffer.wrap(unsignedBytes);
            byte[] magic = new byte[4];
            b.get(magic);
            if (!Arrays.equals(magic, MAGIC)) {
                return null;
            }
            byte version = b.get();
            if (version != VERSION) {
                return null;
            }
            byte kind = b.get();
            long dialogId = b.getLong();
            long senderUid = b.getLong();
            long senderDeviceId = b.getLong();
            long targetUid = b.getLong();
            long targetDeviceId = b.getLong();
            long createdAt = b.getLong();
            byte[] nonce = new byte[12];
            b.get(nonce);
            byte[] header = SpiderCodec.slice(unsignedBytes, 0, HEADER_BYTES);

            if (targetUid != recipient.bundle.userId || targetDeviceId != recipient.bundle.deviceId) {
                return null;
            }
            if (senderUid != trustedSenderBundle.userId || senderDeviceId != trustedSenderBundle.deviceId) {
                return null;
            }
            if (kind == KIND_OWN_DEVICE && senderUid != recipient.bundle.userId) {
                return null; // peer can NEVER send own-device history transfer
            }

            byte[] ephPub = new byte[SpiderPq.X25519_BYTES];
            b.get(ephPub);
            byte[] kemCt = new byte[SpiderPq.MLKEM_CIPHERTEXT_BYTES];
            b.get(kemCt);
            byte[] wrappedKey = new byte[SpiderCrypto.KEY_BYTES + SpiderCrypto.TAG_BYTES];
            b.get(wrappedKey);
            int cipherLen = b.getInt();
            if (cipherLen < SpiderCrypto.TAG_BYTES || b.remaining() != cipherLen) {
                return null;
            }
            byte[] cipherBody = new byte[cipherLen];
            b.get(cipherBody);

            byte[] ssKem = SpiderPq.mlKemDecapsulate(recipient.mlkemPrivate, kemCt);
            byte[] ssX = SpiderPq.x25519(recipient.x25519Private, ephPub);
            byte[] kek = deriveKek(ssKem, ssX, header, ephPub, recipient.bundle.x25519, kemCt);
            byte[] transferKey = SpiderCrypto.aeadOpen(kek, new byte[SpiderCrypto.NONCE_BYTES], wrappedKey, WRAP_LABEL);
            Arrays.fill(ssKem, (byte) 0);
            Arrays.fill(ssX, (byte) 0);
            Arrays.fill(kek, (byte) 0);
            if (transferKey == null || transferKey.length != SpiderCrypto.KEY_BYTES) {
                return null;
            }
            byte[] deflated = gcm(Cipher.DECRYPT_MODE, transferKey, nonce, header, cipherBody);
            Arrays.fill(transferKey, (byte) 0);
            byte[] plainList = inflateZlib(deflated);

            OpenedTransfer out = new OpenedTransfer();
            out.kind = kind;
            out.dialogId = dialogId;
            out.senderUid = senderUid;
            out.senderDeviceId = senderDeviceId;
            out.targetUid = targetUid;
            out.targetDeviceId = targetDeviceId;
            out.createdAt = createdAt;
            out.records = decodeRecordsList(plainList);
            return out;
        } catch (Throwable e) {
            return null;
        }
    }

    private static byte[] deriveKek(byte[] ssKem, byte[] ssX, byte[] header, byte[] ephPub, byte[] targetX, byte[] kemCt) {
        return SpiderCrypto.hkdf(
                SpiderControl.concat(ssKem, ssX),
                null,
                SpiderControl.concat(KEK_LABEL, header, ephPub, targetX, kemCt),
                SpiderCrypto.KEY_BYTES
        );
    }

    private static byte[] encodeRecordsList(List<SpiderArchiveCodec.Record> records) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int cnt = records == null ? 0 : records.size();
        out.write(ByteBuffer.allocate(4).putInt(cnt).array());
        if (records != null) {
            for (SpiderArchiveCodec.Record r : records) {
                byte[] packed = SpiderArchiveCodec.packRecord(r);
                out.write(ByteBuffer.allocate(4).putInt(packed.length).array());
                out.write(packed);
            }
        }
        return out.toByteArray();
    }

    private static List<SpiderArchiveCodec.Record> decodeRecordsList(byte[] raw) {
        ByteBuffer b = ByteBuffer.wrap(raw);
        int cnt = b.getInt();
        if (cnt < 0 || cnt > 2_000_000) {
            throw new IllegalArgumentException("bad count");
        }
        List<SpiderArchiveCodec.Record> out = new ArrayList<>(Math.min(cnt, 1024));
        for (int i = 0; i < cnt; i++) {
            int len = b.getInt();
            if (len < 0 || b.remaining() < len) {
                throw new IllegalArgumentException("truncated record");
            }
            byte[] bytes = new byte[len];
            b.get(bytes);
            SpiderArchiveCodec.Record r = SpiderArchiveCodec.unpackRecord(bytes);
            if (r == null) {
                throw new IllegalArgumentException("malformed record");
            }
            out.add(r);
        }
        return out;
    }

    private static byte[] gcm(int mode, byte[] key, byte[] nonce, byte[] aad, byte[] input) throws GeneralSecurityException {
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(mode, new SecretKeySpec(key, "AES"), new GCMParameterSpec(SpiderCrypto.TAG_BYTES * 8, nonce));
        c.updateAAD(aad);
        return c.doFinal(input);
    }

    private static byte[] deflateZlib(byte[] data) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(64, data.length / 2));
        Deflater def = new Deflater(Deflater.DEFAULT_COMPRESSION, false);
        try (DeflaterOutputStream dos = new DeflaterOutputStream(out, def)) {
            dos.write(data);
        } finally {
            def.end();
        }
        return out.toByteArray();
    }

    private static byte[] inflateZlib(byte[] data) throws IOException {
        try (InflaterInputStream iis = new InflaterInputStream(new ByteArrayInputStream(data));
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[16 * 1024];
            int n;
            while ((n = iis.read(buf)) >= 0) {
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        }
    }
}
