/*
 * Spidergram: encrypted backup codec (.spiderbackup, format v1) for A4.
 * Pure Java (no Android classes), byte-identical to Desktop src/spidergram/core/backupCodec.ts.
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram;

import org.bouncycastle.crypto.generators.Argon2BytesGenerator;
import org.bouncycastle.crypto.params.Argon2Parameters;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.InflaterInputStream;

import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Format v1 of {@code .spiderbackup}:
 *
 * <pre>
 * header  = "SPBK"(4) || version(1)=1 || argonMemKiB(4) || argonIter(2) || argonPar(1)
 *           || partIndex(2) || partCount(2) || salt(16) || backupId(16)           [48 bytes]
 * ikm     = Argon2id(password = 30 ASCII digits, salt, m=argonMemKiB, t=argonIter, p=argonPar, len=32)
 * key     = HKDF-SHA256(ikm, salt=null, info="spidergram/backup/1" || header, len=32)
 * inner   = deflate(innerVersion(1)=1 || ownerUid(8) || createdAt(8) || TLV frames... || TAG_END(0))
 * padded  = be64(inner.length) || inner || 0x00*(SpiderFile.paddedLength(8 + inner.length) - (8 + inner.length))
 * body    = chunk_0 || chunk_1 || ... || chunk_{n-1}
 * chunk_i = AES-256-GCM(key, nonce_i, padded[i*64KiB .. +64KiB], aad = header)   [+ 16 byte tag]
 * nonce_i = last(1) || 0x000000 || be64(i)                                       [same as SpiderFile]
 * trailer = SHA-256(header || body)                                              [32 bytes]
 * </pre>
 *
 * The public SHA-256 trailer over ciphertext does not reveal any secret and allows deterministic
 * distinction between a damaged/truncated file ({@link ErrorCode#CORRUPTED}) and a wrong recovery
 * code ({@link ErrorCode#WRONG_CODE}). Account id and timestamp exist only inside the encrypted
 * payload, never in the header.
 */
public final class SpiderBackupCodec {

    public static final byte[] MAGIC = new byte[]{'S', 'P', 'B', 'K'};
    public static final byte FORMAT_VERSION = 1;
    public static final byte INNER_VERSION = 1;

    public static final int HEADER_BYTES = 48;
    public static final int SALT_BYTES = 16;
    public static final int BACKUP_ID_BYTES = 16;
    public static final int TRAILER_BYTES = 32;
    public static final int CHUNK_BYTES = 64 * 1024;
    public static final int TAG_BYTES = 16;
    public static final int NONCE_BYTES = 12;
    public static final int KEY_BYTES = 32;

    /** Production Argon2id defaults (64 MiB, 3 passes, 1 lane). */
    public static final int DEFAULT_ARGON_MEM_KIB = 64 * 1024;
    public static final int DEFAULT_ARGON_ITER = 3;
    public static final int DEFAULT_ARGON_PAR = 1;

    /** Sane bounds accepted from untrusted backup headers (prevent DoS on restore). */
    public static final int MIN_ARGON_MEM_KIB = 1024;
    public static final int MAX_ARGON_MEM_KIB = 256 * 1024;
    public static final int MIN_ARGON_ITER = 1;
    public static final int MAX_ARGON_ITER = 16;
    public static final int MIN_ARGON_PAR = 1;
    public static final int MAX_ARGON_PAR = 8;

    /** Default Telegram-safe part split size (1900 MiB). */
    public static final long DEFAULT_MAX_PART_BYTES = 1900L * 1024L * 1024L;

    public static final int RECOVERY_CODE_DIGITS = 30;

    // Inner TLV frame tags
    public static final byte TAG_END = 0;
    public static final byte TAG_RECORD = 1;
    public static final byte TAG_CHAT_SETTING = 2;
    public static final byte TAG_VERIFIED_DEVICE = 3;
    public static final byte TAG_FILE_BLOB = 4;

    // Media categories (7 kinds)
    public static final int MEDIA_PHOTOS = 0;
    public static final int MEDIA_VIDEOS = 1;
    public static final int MEDIA_ROUNDS = 2;
    public static final int MEDIA_VOICES = 3;
    public static final int MEDIA_MUSIC = 4;
    public static final int MEDIA_DOCUMENTS = 5;
    public static final int MEDIA_STICKERS_GIFS = 6;
    public static final int MEDIA_CATEGORY_COUNT = 7;

    // File backup policies (3 states per category)
    public static final int FILE_POLICY_RELAY_ONLY = 0;
    public static final int FILE_POLICY_ALL = 1;
    public static final int FILE_POLICY_NONE = 2;

    // Chat setting bit flags
    public static final int CHAT_FLAG_SEND = 1;
    public static final int CHAT_FLAG_NO_COPY_ME = 1 << 1;
    public static final int CHAT_FLAG_NO_COPY_THEM = 1 << 2;
    public static final int CHAT_FLAG_ALWAYS_ENCRYPT = 1 << 3;
    public static final int CHAT_FLAG_NO_SCREENSHOTS = 1 << 4;
    public static final int CHAT_FLAG_NO_KB_LEARN = 1 << 5;
    public static final int CHAT_FLAG_MAX_PROTECTION = 1 << 6;
    public static final int CHAT_FLAG_CONFIRM_DEVICES = 1 << 7;

    private static final byte[] HKDF_INFO_PREFIX = "spidergram/backup/1".getBytes(StandardCharsets.US_ASCII);
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private SpiderBackupCodec() {
    }

    public enum ErrorCode {
        WRONG_CODE,
        CORRUPTED,
        WRONG_ACCOUNT,
        UNSUPPORTED_VERSION,
        INCOMPLETE_PARTS
    }

    public static final class BackupException extends Exception {
        public final ErrorCode code;

        public BackupException(ErrorCode code, String message) {
            super(message);
            this.code = code;
        }
    }

    public static final class KdfParams {
        public final int memKiB;
        public final int iterations;
        public final int parallelism;

        public KdfParams(int memKiB, int iterations, int parallelism) {
            this.memKiB = memKiB;
            this.iterations = iterations;
            this.parallelism = parallelism;
        }

        public static KdfParams defaults() {
            return new KdfParams(DEFAULT_ARGON_MEM_KIB, DEFAULT_ARGON_ITER, DEFAULT_ARGON_PAR);
        }
    }

    public static final class Header {
        public byte version;
        public int memKiB;
        public int iterations;
        public int parallelism;
        public int partIndex;
        public int partCount;
        public byte[] salt;
        public byte[] backupId;
        public byte[] raw;
    }

    public static final class ChatSetting {
        public long dialogId;
        public int flags;
        public byte notifyMode; // 0=inherit, 1=name+text, 2=name only, 3=nothing
        public List<Long> plainTopics = new ArrayList<>();
    }

    /** Public-only verified device record (NEVER contains any private keys). */
    public static final class VerifiedDevice {
        public long dialogId;
        public long userId;
        public long deviceId;
        public boolean verified;
        public byte[] ed25519Public;
        public String label = "";
    }

    public static final class FileBlob {
        public byte[] id; // 16-byte wireId or objectId hash
        public byte category;
        public String name = "";
        public byte[] data;
    }

    public static final class Payload {
        public long ownerUid;
        public long createdAt;
        public List<SpiderArchiveCodec.Record> records = new ArrayList<>();
        public List<ChatSetting> chatSettings = new ArrayList<>();
        public List<VerifiedDevice> verifiedDevices = new ArrayList<>();
        public List<FileBlob> files = new ArrayList<>();
    }

    // ---- Recovery code (30 digits, 6 groups of 5, ~99.66 bits) ----------------------------------

    /** Generates 30 cryptographically random digits formatted in groups of 5 with hyphens. */
    public static String generateRecoveryCode() {
        StringBuilder sb = new StringBuilder(RECOVERY_CODE_DIGITS + 5);
        for (int i = 0; i < RECOVERY_CODE_DIGITS; i++) {
            if (i > 0 && i % 5 == 0) {
                sb.append('-');
            }
            sb.append((char) ('0' + SECURE_RANDOM.nextInt(10)));
        }
        return sb.toString();
    }

    /** Strips whitespace/hyphens and validates exactly 30 ASCII digits; returns null if invalid. */
    public static String normalizeRecoveryCode(String input) {
        if (input == null) {
            return null;
        }
        StringBuilder digits = new StringBuilder(RECOVERY_CODE_DIGITS);
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            if (c >= '0' && c <= '9') {
                digits.append(c);
            } else if (c == '-' || c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\u2013' || c == '\u2014') {
                // allowed separator
            } else {
                return null;
            }
        }
        return digits.length() == RECOVERY_CODE_DIGITS ? digits.toString() : null;
    }

    public static String formatRecoveryCode(String digits30) {
        String norm = normalizeRecoveryCode(digits30);
        if (norm == null) {
            return null;
        }
        StringBuilder sb = new StringBuilder(35);
        for (int i = 0; i < RECOVERY_CODE_DIGITS; i++) {
            if (i > 0 && i % 5 == 0) {
                sb.append('-');
            }
            sb.append(norm.charAt(i));
        }
        return sb.toString();
    }

    // ---- KDF: Argon2id + HKDF-SHA256 ------------------------------------------------------------

    public static byte[] deriveBackupKey(String recoveryCode, byte[] headerRaw, int memKiB, int iterations, int parallelism, byte[] salt) {
        String norm = normalizeRecoveryCode(recoveryCode);
        if (norm == null) {
            throw new IllegalArgumentException("invalid recovery code");
        }
        Argon2Parameters params = new Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
                .withVersion(Argon2Parameters.ARGON2_VERSION_13)
                .withIterations(iterations)
                .withMemoryAsKB(memKiB)
                .withParallelism(parallelism)
                .withSalt(salt)
                .build();
        Argon2BytesGenerator gen = new Argon2BytesGenerator();
        gen.init(params);
        byte[] ikm = new byte[KEY_BYTES];
        byte[] pwd = norm.getBytes(StandardCharsets.US_ASCII);
        try {
            gen.generateBytes(pwd, ikm, 0, KEY_BYTES);
            byte[] info = SpiderControl.concat(HKDF_INFO_PREFIX, headerRaw);
            return SpiderCrypto.hkdf(ikm, null, info, KEY_BYTES);
        } finally {
            Arrays.fill(ikm, (byte) 0);
            Arrays.fill(pwd, (byte) 0);
        }
    }

    // ---- Header packing / parsing ---------------------------------------------------------------

    public static byte[] packHeader(int memKiB, int iterations, int parallelism, int partIndex, int partCount, byte[] salt, byte[] backupId) {
        if (salt == null || salt.length != SALT_BYTES || backupId == null || backupId.length != BACKUP_ID_BYTES) {
            throw new IllegalArgumentException("bad salt or backupId");
        }
        ByteBuffer b = ByteBuffer.allocate(HEADER_BYTES);
        b.put(MAGIC);
        b.put(FORMAT_VERSION);
        b.putInt(memKiB);
        b.putShort((short) iterations);
        b.put((byte) parallelism);
        b.putShort((short) partIndex);
        b.putShort((short) partCount);
        b.put(salt);
        b.put(backupId);
        return b.array();
    }

    public static Header parseHeader(byte[] fileBytes) throws BackupException {
        if (fileBytes == null || fileBytes.length < HEADER_BYTES + TAG_BYTES + TRAILER_BYTES) {
            throw new BackupException(ErrorCode.CORRUPTED, "file too short");
        }
        if (fileBytes[0] != MAGIC[0] || fileBytes[1] != MAGIC[1] || fileBytes[2] != MAGIC[2] || fileBytes[3] != MAGIC[3]) {
            throw new BackupException(ErrorCode.CORRUPTED, "bad magic");
        }
        byte version = fileBytes[4];
        if (version != FORMAT_VERSION) {
            throw new BackupException(ErrorCode.UNSUPPORTED_VERSION, "unsupported version " + (version & 0xff));
        }
        ByteBuffer b = ByteBuffer.wrap(fileBytes, 5, HEADER_BYTES - 5);
        Header h = new Header();
        h.version = version;
        h.memKiB = b.getInt();
        h.iterations = b.getShort() & 0xffff;
        h.parallelism = b.get() & 0xff;
        h.partIndex = b.getShort() & 0xffff;
        h.partCount = b.getShort() & 0xffff;
        h.salt = new byte[SALT_BYTES];
        b.get(h.salt);
        h.backupId = new byte[BACKUP_ID_BYTES];
        b.get(h.backupId);
        h.raw = Arrays.copyOf(fileBytes, HEADER_BYTES);

        if (h.memKiB < MIN_ARGON_MEM_KIB || h.memKiB > MAX_ARGON_MEM_KIB
                || h.iterations < MIN_ARGON_ITER || h.iterations > MAX_ARGON_ITER
                || h.parallelism < MIN_ARGON_PAR || h.parallelism > MAX_ARGON_PAR
                || h.partCount <= 0 || h.partIndex >= h.partCount) {
            throw new BackupException(ErrorCode.CORRUPTED, "invalid header parameters");
        }
        return h;
    }

    // ---- Inner TLV encoding / decoding ----------------------------------------------------------

    public static byte[] encodeInner(Payload p) throws IOException {
        ByteArrayOutputStream raw = new ByteArrayOutputStream();
        raw.write(INNER_VERSION);
        raw.write(be64(p.ownerUid));
        raw.write(be64(p.createdAt));

        for (ChatSetting cs : p.chatSettings) {
            int topicCount = cs.plainTopics == null ? 0 : Math.min(65535, cs.plainTopics.size());
            ByteBuffer b = ByteBuffer.allocate(8 + 4 + 1 + 2 + topicCount * 8);
            b.putLong(cs.dialogId);
            b.putInt(cs.flags);
            b.put(cs.notifyMode);
            b.putShort((short) topicCount);
            for (int i = 0; i < topicCount; i++) {
                b.putLong(cs.plainTopics.get(i));
            }
            writeFrame(raw, TAG_CHAT_SETTING, b.array());
        }

        for (VerifiedDevice vd : p.verifiedDevices) {
            byte[] pub = vd.ed25519Public == null ? new byte[0] : vd.ed25519Public;
            byte[] lbl = vd.label == null ? new byte[0] : vd.label.getBytes(StandardCharsets.UTF_8);
            ByteBuffer b = ByteBuffer.allocate(8 + 8 + 8 + 1 + 2 + pub.length + 2 + lbl.length);
            b.putLong(vd.dialogId);
            b.putLong(vd.userId);
            b.putLong(vd.deviceId);
            b.put((byte) (vd.verified ? 1 : 0));
            b.putShort((short) pub.length);
            b.put(pub);
            b.putShort((short) lbl.length);
            b.put(lbl);
            writeFrame(raw, TAG_VERIFIED_DEVICE, b.array());
        }

        for (SpiderArchiveCodec.Record r : p.records) {
            writeFrame(raw, TAG_RECORD, SpiderArchiveCodec.packRecord(r));
        }

        for (FileBlob fb : p.files) {
            if (fb == null || fb.id == null || fb.id.length != 16 || fb.data == null) {
                continue;
            }
            byte[] nameBytes = fb.name == null ? new byte[0] : fb.name.getBytes(StandardCharsets.UTF_8);
            ByteBuffer b = ByteBuffer.allocate(16 + 1 + 2 + nameBytes.length + fb.data.length);
            b.put(fb.id);
            b.put(fb.category);
            b.putShort((short) nameBytes.length);
            b.put(nameBytes);
            b.put(fb.data);
            writeFrame(raw, TAG_FILE_BLOB, b.array());
        }

        // TAG_END
        raw.write(TAG_END);
        raw.write(be32(0));
        return raw.toByteArray();
    }

    public static Payload decodeInner(byte[] raw) throws BackupException {
        if (raw == null || raw.length < 1 + 8 + 8 + 5) {
            throw new BackupException(ErrorCode.CORRUPTED, "inner payload too short");
        }
        ByteBuffer b = ByteBuffer.wrap(raw);
        byte ver = b.get();
        if (ver != INNER_VERSION) {
            throw new BackupException(ErrorCode.UNSUPPORTED_VERSION, "unsupported inner version " + (ver & 0xff));
        }
        Payload p = new Payload();
        p.ownerUid = b.getLong();
        p.createdAt = b.getLong();

        boolean sawEnd = false;
        while (b.remaining() >= 5) {
            byte tag = b.get();
            int len = b.getInt();
            if (len < 0 || b.remaining() < len) {
                throw new BackupException(ErrorCode.CORRUPTED, "truncated TLV frame");
            }
            byte[] frame = new byte[len];
            b.get(frame);
            if (tag == TAG_END) {
                if (len != 0) {
                    throw new BackupException(ErrorCode.CORRUPTED, "non-empty TAG_END");
                }
                sawEnd = true;
                break;
            } else if (tag == TAG_RECORD) {
                SpiderArchiveCodec.Record r = SpiderArchiveCodec.unpackRecord(frame);
                if (r == null) {
                    throw new BackupException(ErrorCode.CORRUPTED, "malformed archive record");
                }
                p.records.add(r);
            } else if (tag == TAG_CHAT_SETTING) {
                if (frame.length < 15) {
                    throw new BackupException(ErrorCode.CORRUPTED, "malformed chat setting");
                }
                ByteBuffer fb = ByteBuffer.wrap(frame);
                ChatSetting cs = new ChatSetting();
                cs.dialogId = fb.getLong();
                cs.flags = fb.getInt();
                cs.notifyMode = fb.get();
                int cnt = fb.getShort() & 0xffff;
                if (fb.remaining() != cnt * 8) {
                    throw new BackupException(ErrorCode.CORRUPTED, "malformed plain topics");
                }
                for (int i = 0; i < cnt; i++) {
                    cs.plainTopics.add(fb.getLong());
                }
                p.chatSettings.add(cs);
            } else if (tag == TAG_VERIFIED_DEVICE) {
                if (frame.length < 29) {
                    throw new BackupException(ErrorCode.CORRUPTED, "malformed verified device");
                }
                ByteBuffer fb = ByteBuffer.wrap(frame);
                VerifiedDevice vd = new VerifiedDevice();
                vd.dialogId = fb.getLong();
                vd.userId = fb.getLong();
                vd.deviceId = fb.getLong();
                vd.verified = fb.get() != 0;
                int pubLen = fb.getShort() & 0xffff;
                if (fb.remaining() < pubLen + 2) {
                    throw new BackupException(ErrorCode.CORRUPTED, "malformed device pubkey");
                }
                vd.ed25519Public = new byte[pubLen];
                fb.get(vd.ed25519Public);
                int lblLen = fb.getShort() & 0xffff;
                if (fb.remaining() != lblLen) {
                    throw new BackupException(ErrorCode.CORRUPTED, "malformed device label");
                }
                byte[] lbl = new byte[lblLen];
                fb.get(lbl);
                vd.label = new String(lbl, StandardCharsets.UTF_8);
                p.verifiedDevices.add(vd);
            } else if (tag == TAG_FILE_BLOB) {
                if (frame.length < 19) {
                    throw new BackupException(ErrorCode.CORRUPTED, "malformed file blob");
                }
                ByteBuffer fb = ByteBuffer.wrap(frame);
                FileBlob blob = new FileBlob();
                blob.id = new byte[16];
                fb.get(blob.id);
                blob.category = fb.get();
                int nLen = fb.getShort() & 0xffff;
                if (fb.remaining() < nLen) {
                    throw new BackupException(ErrorCode.CORRUPTED, "malformed file name");
                }
                byte[] nb = new byte[nLen];
                fb.get(nb);
                blob.name = new String(nb, StandardCharsets.UTF_8);
                blob.data = new byte[fb.remaining()];
                fb.get(blob.data);
                p.files.add(blob);
            }
            // Unknown future tags are skipped gracefully for forward compatibility
        }
        if (!sawEnd || b.hasRemaining()) {
            throw new BackupException(ErrorCode.CORRUPTED, "missing TAG_END or trailing data");
        }
        return p;
    }

    // ---- Seal / Open single-part and multi-part .spiderbackup -----------------------------------

    public static byte[] sealSinglePart(Payload payload, String recoveryCode, KdfParams kdf) throws IOException {
        return sealSinglePart(payload, recoveryCode, kdf, SpiderCrypto.randomBytes(SALT_BYTES), SpiderCrypto.randomBytes(BACKUP_ID_BYTES), 0, 1);
    }

    public static byte[] sealSinglePart(Payload payload, String recoveryCode, KdfParams kdf, byte[] salt, byte[] backupId, int partIndex, int partCount) throws IOException {
        byte[] header = packHeader(kdf.memKiB, kdf.iterations, kdf.parallelism, partIndex, partCount, salt, backupId);
        byte[] key = deriveBackupKey(recoveryCode, header, kdf.memKiB, kdf.iterations, kdf.parallelism, salt);
        try {
            byte[] inner = encodeInner(payload);
            byte[] deflated = deflateZlib(inner);
            long unpaddedLen = 8L + deflated.length;
            long paddedLen = SpiderFile.paddedLength(unpaddedLen);
            if (paddedLen > Integer.MAX_VALUE) {
                throw new IOException("part exceeds memory limit; split into multiple parts");
            }
            byte[] padded = new byte[(int) paddedLen];
            ByteBuffer.wrap(padded, 0, 8).putLong(deflated.length);
            System.arraycopy(deflated, 0, padded, 8, deflated.length);

            ByteArrayOutputStream out = new ByteArrayOutputStream(HEADER_BYTES + padded.length + 1024);
            out.write(header);
            int totalChunks = (int) SpiderFile.chunkCount(padded.length);
            for (int i = 0; i < totalChunks; i++) {
                int off = i * CHUNK_BYTES;
                int len = Math.min(CHUNK_BYTES, padded.length - off);
                boolean last = (i == totalChunks - 1);
                byte[] ct;
                try {
                    ct = gcmChunk(Cipher.ENCRYPT_MODE, key, i, last, header, padded, off, len);
                } catch (AEADBadTagException e) {
                    throw new IllegalStateException(e);
                }
                out.write(ct);
            }
            byte[] bodyAndHeader = out.toByteArray();
            byte[] trailer = sha256(bodyAndHeader);
            out.write(trailer);
            return out.toByteArray();
        } finally {
            Arrays.fill(key, (byte) 0);
        }
    }

    /**
     * Creates a backup split into 1..N parts when total size exceeds {@code maxPartBytes}
     * (Telegram's 2 GB file cap). Part 0 contains settings, verified devices, and records; files
     * are distributed across parts without exceeding {@code maxPartBytes}.
     */
    public static List<byte[]> sealMultiPart(Payload payload, String recoveryCode, KdfParams kdf, long maxPartBytes) throws IOException {
        if (maxPartBytes <= 0) {
            maxPartBytes = DEFAULT_MAX_PART_BYTES;
        }
        // Group files into buckets fitting maxPartBytes (leave generous margin for framing & padding)
        long budget = Math.max(64 * 1024, (long) (maxPartBytes * 0.85));
        List<Payload> parts = new ArrayList<>();
        Payload first = new Payload();
        first.ownerUid = payload.ownerUid;
        first.createdAt = payload.createdAt;
        first.records = payload.records;
        first.chatSettings = payload.chatSettings;
        first.verifiedDevices = payload.verifiedDevices;

        long curSize = estimateCoreBytes(first);
        Payload current = first;
        parts.add(current);

        for (FileBlob fb : payload.files) {
            long fSize = fb == null || fb.data == null ? 0 : fb.data.length + 64L;
            if (!current.files.isEmpty() && curSize + fSize > budget) {
                current = new Payload();
                current.ownerUid = payload.ownerUid;
                current.createdAt = payload.createdAt;
                parts.add(current);
                curSize = 64L;
            }
            current.files.add(fb);
            curSize += fSize;
        }

        byte[] backupId = SpiderCrypto.randomBytes(BACKUP_ID_BYTES);
        List<byte[]> out = new ArrayList<>(parts.size());
        for (int i = 0; i < parts.size(); i++) {
            byte[] salt = SpiderCrypto.randomBytes(SALT_BYTES);
            out.add(sealSinglePart(parts.get(i), recoveryCode, kdf, salt, backupId, i, parts.size()));
        }
        return out;
    }

    /**
     * Verifies and opens a single backup file in full BEFORE returning any data.
     * Distinguishes {@link ErrorCode#CORRUPTED}, {@link ErrorCode#WRONG_CODE},
     * {@link ErrorCode#WRONG_ACCOUNT}, and {@link ErrorCode#UNSUPPORTED_VERSION}.
     */
    public static Payload openSinglePart(byte[] fileBytes, String recoveryCode, long expectedOwnerUid) throws BackupException {
        Header h = parseHeader(fileBytes);
        // 1. Verify transport integrity (SHA-256 trailer over header || ciphertext)
        int payloadEnd = fileBytes.length - TRAILER_BYTES;
        byte[] expectedTrailer = Arrays.copyOfRange(fileBytes, payloadEnd, fileBytes.length);
        byte[] actualTrailer = sha256Range(fileBytes, 0, payloadEnd);
        if (!MessageDigest.isEqual(expectedTrailer, actualTrailer)) {
            throw new BackupException(ErrorCode.CORRUPTED, "checksum mismatch");
        }
        int cipherLen = payloadEnd - HEADER_BYTES;
        long plainLen = SpiderFile.plainLength(cipherLen);
        if (plainLen < 8 || plainLen > Integer.MAX_VALUE) {
            throw new BackupException(ErrorCode.CORRUPTED, "invalid ciphertext length");
        }

        String norm = normalizeRecoveryCode(recoveryCode);
        if (norm == null) {
            throw new BackupException(ErrorCode.WRONG_CODE, "invalid recovery code format");
        }
        byte[] key = deriveBackupKey(norm, h.raw, h.memKiB, h.iterations, h.parallelism, h.salt);
        try {
            byte[] padded = new byte[(int) plainLen];
            int chunkCipherLen = CHUNK_BYTES + TAG_BYTES;
            int totalChunks = (int) SpiderFile.chunkCount(plainLen);
            int inOff = HEADER_BYTES;
            int outOff = 0;
            for (int i = 0; i < totalChunks; i++) {
                boolean last = (i == totalChunks - 1);
                int cLen = last ? (payloadEnd - inOff) : chunkCipherLen;
                if (cLen < TAG_BYTES) {
                    throw new BackupException(ErrorCode.CORRUPTED, "short chunk");
                }
                byte[] pt;
                try {
                    pt = gcmChunk(Cipher.DECRYPT_MODE, key, i, last, h.raw, fileBytes, inOff, cLen);
                } catch (AEADBadTagException e) {
                    throw new BackupException(ErrorCode.WRONG_CODE, "wrong recovery code");
                }
                System.arraycopy(pt, 0, padded, outOff, pt.length);
                inOff += cLen;
                outOff += pt.length;
            }

            long compressedLen = ByteBuffer.wrap(padded, 0, 8).getLong();
            if (compressedLen <= 0 || 8L + compressedLen > padded.length
                    || SpiderFile.paddedLength(8L + compressedLen) != padded.length) {
                throw new BackupException(ErrorCode.CORRUPTED, "invalid padded length");
            }
            for (int i = (int) (8L + compressedLen); i < padded.length; i++) {
                if (padded[i] != 0) {
                    throw new BackupException(ErrorCode.CORRUPTED, "non-zero padding");
                }
            }
            byte[] inner;
            try {
                inner = inflateZlib(padded, 8, (int) compressedLen);
            } catch (IOException e) {
                throw new BackupException(ErrorCode.CORRUPTED, "decompression failed");
            }
            Payload payload = decodeInner(inner);
            if (expectedOwnerUid != 0 && payload.ownerUid != expectedOwnerUid) {
                throw new BackupException(ErrorCode.WRONG_ACCOUNT, "backup belongs to another account");
            }
            return payload;
        } finally {
            Arrays.fill(key, (byte) 0);
        }
    }

    /** Verifies and merges all parts of a multi-part backup before returning. */
    public static Payload openMultiPart(List<byte[]> partFiles, String recoveryCode, long expectedOwnerUid) throws BackupException {
        if (partFiles == null || partFiles.isEmpty()) {
            throw new BackupException(ErrorCode.CORRUPTED, "no backup parts");
        }
        Header firstHeader = parseHeader(partFiles.get(0));
        int expectedCount = firstHeader.partCount;
        if (partFiles.size() != expectedCount) {
            throw new BackupException(ErrorCode.INCOMPLETE_PARTS, "expected " + expectedCount + " parts, got " + partFiles.size());
        }
        Payload[] opened = new Payload[expectedCount];
        for (byte[] pf : partFiles) {
            Header h = parseHeader(pf);
            if (!Arrays.equals(h.backupId, firstHeader.backupId) || h.partCount != expectedCount) {
                throw new BackupException(ErrorCode.CORRUPTED, "mismatched backupId across parts");
            }
            if (opened[h.partIndex] != null) {
                throw new BackupException(ErrorCode.CORRUPTED, "duplicate partIndex " + h.partIndex);
            }
            opened[h.partIndex] = openSinglePart(pf, recoveryCode, expectedOwnerUid);
        }
        Payload merged = new Payload();
        merged.ownerUid = opened[0].ownerUid;
        merged.createdAt = opened[0].createdAt;
        for (Payload part : opened) {
            if (part.ownerUid != merged.ownerUid) {
                throw new BackupException(ErrorCode.CORRUPTED, "mismatched ownerUid across parts");
            }
            merged.records.addAll(part.records);
            merged.chatSettings.addAll(part.chatSettings);
            merged.verifiedDevices.addAll(part.verifiedDevices);
            merged.files.addAll(part.files);
        }
        return merged;
    }

    // ---- Helpers --------------------------------------------------------------------------------

    private static long estimateCoreBytes(Payload p) {
        long sum = 64;
        for (SpiderArchiveCodec.Record r : p.records) {
            sum += 128 + (r.body == null ? 0 : r.body.length);
        }
        sum += p.chatSettings.size() * 64L + p.verifiedDevices.size() * 128L;
        return sum;
    }

    private static void writeFrame(ByteArrayOutputStream out, byte tag, byte[] payload) throws IOException {
        out.write(tag);
        out.write(be32(payload.length));
        out.write(payload);
    }

    private static byte[] be32(int v) {
        return ByteBuffer.allocate(4).putInt(v).array();
    }

    private static byte[] be64(long v) {
        return ByteBuffer.allocate(8).putLong(v).array();
    }

    private static byte[] gcmChunk(int mode, byte[] key, long index, boolean last, byte[] aad, byte[] in, int off, int len) throws AEADBadTagException {
        try {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(mode, new SecretKeySpec(key, "AES"), new GCMParameterSpec(TAG_BYTES * 8, SpiderFile.nonce(index, last)));
            c.updateAAD(aad);
            return c.doFinal(in, off, len);
        } catch (AEADBadTagException e) {
            throw e;
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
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

    private static byte[] inflateZlib(byte[] data, int off, int len) throws IOException {
        try (InflaterInputStream iis = new InflaterInputStream(new ByteArrayInputStream(data, off, len));
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[16 * 1024];
            int n;
            while ((n = iis.read(buf)) >= 0) {
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        }
    }

    private static byte[] sha256(byte[] data) {
        return sha256Range(data, 0, data.length);
    }

    private static byte[] sha256Range(byte[] data, int off, int len) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update(data, off, len);
            return md.digest();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
