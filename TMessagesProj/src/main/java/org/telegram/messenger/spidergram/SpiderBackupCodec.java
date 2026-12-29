/*
 * Spidergram: streaming encrypted backup codec (.spiderbackup, format v1) for A4.
 * Pure Java (no Android classes), byte-identical to Desktop src/spidergram/core/backupCodec.ts.
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram;

import org.bouncycastle.crypto.generators.Argon2BytesGenerator;
import org.bouncycastle.crypto.params.Argon2Parameters;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Streaming format v1 of {@code .spiderbackup}:
 *
 * <pre>
 * header   = "SPBK"(4) || version(1)=1 || argonMemKiB(4) || argonIter(2) || argonPar(1)
 *            || partIndex(2) || partCount(2) || salt(16) || backupId(16)          [48 bytes]
 * ikm      = Argon2id(password = 30 ASCII digits, salt, m=argonMemKiB, t=argonIter, p=argonPar, len=32)
 * key      = HKDF-SHA256(ikm, salt=null, info="spidergram/backup/1" || header, len=32)
 * inner    = innerVersion(1)=1 || ownerUid(8) || createdAt(8) || TLV frames... || TAG_END(0)
 * blocks   = (be32(compLen) || zlib(rawSlice[<=64KiB]))* || be32(0)
 * padded   = blocks || 0x00*(SpiderFile.paddedLength(blocks.length) - blocks.length)
 * body     = chunk_0 || chunk_1 || ... || chunk_{n-1}
 * chunk_i  = AES-256-GCM(key, nonce_i, padded[i*64KiB .. +64KiB], aad = header)   [+ 16 byte tag]
 * nonce_i  = last(1) || 0x000000 || be64(i)                                       [same as SpiderFile]
 * trailer  = SHA-256(header || body)                                              [32 bytes]
 * </pre>
 *
 * Both writing and two-pass restore (Verify -> Apply) stream with O(64 KiB) working memory
 * regardless of total backup size or media file sizes.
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
    public static final int RAW_BLOCK_BYTES = 64 * 1024;
    public static final int MAX_COMP_BLOCK_BYTES = 128 * 1024;
    public static final int FILE_IO_CHUNK_BYTES = 32 * 1024;
    public static final int TAG_BYTES = 16;
    public static final int NONCE_BYTES = 12;
    public static final int KEY_BYTES = 32;
    public static final int MAX_METADATA_FRAME_BYTES = 16 * 1024 * 1024;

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

    // Chat setting bit flags (for dialogId == 0 global defaults, bits 3..7 hold global booleans;
    // for dialogId != 0 per-chat entries, bits 0..2 hold lock & NoCopy and bits 8..17 hold 2-bit tri-state overrides)
    /** Not set only if the user has switched encryption off in this chat (not: there is no key yet). */
    public static final int CHAT_FLAG_SEND = 1;
    public static final int CHAT_FLAG_NO_COPY_ME = 1 << 1;
    public static final int CHAT_FLAG_NO_COPY_THEM = 1 << 2;
    public static final int CHAT_FLAG_ALWAYS_ENCRYPT = 1 << 3;
    public static final int CHAT_FLAG_NO_SCREENSHOTS = 1 << 4;
    public static final int CHAT_FLAG_NO_KB_LEARN = 1 << 5;
    public static final int CHAT_FLAG_MAX_PROTECTION = 1 << 6;
    public static final int CHAT_FLAG_CONFIRM_DEVICES = 1 << 7;

    // 2-bit tri-state per-chat A5 overrides (0=INHERIT, 1=ON, 2=OFF) in flags bits 8..17
    public static final int CHAT_OV_SHIFT_ALWAYS_ENCRYPT = 8;
    public static final int CHAT_OV_SHIFT_NO_SCREENSHOTS = 10;
    public static final int CHAT_OV_SHIFT_NO_KB_LEARN = 12;
    public static final int CHAT_OV_SHIFT_MAX_PROTECTION = 14;
    public static final int CHAT_OV_SHIFT_CONFIRM_DEVICES = 16;

    public static int packChatOverrideBits(int ovAlways, int ovNoShot, int ovNoKb, int ovMax, int ovConfirm) {
        return ((ovAlways & 3) << CHAT_OV_SHIFT_ALWAYS_ENCRYPT)
                | ((ovNoShot & 3) << CHAT_OV_SHIFT_NO_SCREENSHOTS)
                | ((ovNoKb & 3) << CHAT_OV_SHIFT_NO_KB_LEARN)
                | ((ovMax & 3) << CHAT_OV_SHIFT_MAX_PROTECTION)
                | ((ovConfirm & 3) << CHAT_OV_SHIFT_CONFIRM_DEVICES);
    }

    public static int extractChatOverride(int flags, int shift) {
        int v = (flags >>> shift) & 3;
        return (v == 1 || v == 2) ? v : 0;
    }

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

    // ---- Streaming I/O abstractions -------------------------------------------------------------

    /** Re-openable binary source for a single backup part (disk File, SAF Uri, or byte[]). */
    public interface PartSource {
        long size() throws IOException;
        InputStream open() throws IOException;
    }

    public static PartSource filePartSource(File file) {
        return new PartSource() {
            @Override
            public long size() {
                return file.length();
            }

            @Override
            public InputStream open() throws IOException {
                return new FileInputStream(file);
            }
        };
    }

    public static PartSource bytesPartSource(byte[] data) {
        return new PartSource() {
            @Override
            public long size() {
                return data == null ? 0 : data.length;
            }

            @Override
            public InputStream open() {
                return new ByteArrayInputStream(data == null ? new byte[0] : data);
            }
        };
    }

    /** Streamable file attachment entry written into a backup part without loading the whole file into RAM. */
    public interface FileEntrySource {
        byte[] id();
        byte category();
        String name();
        long dataSize();
        InputStream openStream() throws IOException;
        /** Optional hook invoked after this file finishes streaming (e.g. to delete a relay temp file). */
        default void onFinished() {
        }
    }

    /** Producer feeding records, settings, devices, and files lazily into a streaming backup part. */
    public interface StreamWriterFeed {
        void writeItems(ItemEmitter emitter) throws IOException;
    }

    public interface ItemEmitter {
        void emitChatSetting(ChatSetting cs) throws IOException;
        void emitVerifiedDevice(VerifiedDevice vd) throws IOException;
        void emitRecord(SpiderArchiveCodec.Record rec) throws IOException;
        void emitFile(FileEntrySource file) throws IOException;
    }

    /** Consumer receiving verified items during Pass 2 of streaming restore. */
    public interface RestoreSink {
        void onChatSetting(ChatSetting cs) throws IOException;
        void onVerifiedDevice(VerifiedDevice vd) throws IOException;
        void onRecord(SpiderArchiveCodec.Record rec) throws IOException;
        /** Return an OutputStream for the file bytes (or null to skip), closed after all bytes are written. */
        OutputStream openFileSink(byte[] id, byte category, String name, long dataSize) throws IOException;
        /** Called after OutputStream closes successfully for a file. */
        default void onFileCommitted(byte[] id, byte category, String name) throws IOException {
        }
        /** Called if an error happens mid-file so partial temp files can be deleted. */
        default void onFileAborted(byte[] id) {
        }
    }

    /** Holds verified part headers and cached Argon2id-derived keys so Pass 2 avoids re-running Argon2id. */
    public static final class VerifiedBackup implements Closeable {
        public final long ownerUid;
        public final long createdAt;
        public final int partCount;
        public final int recordCount;
        public final int fileCount;
        final PartSource[] orderedSources;
        final Header[] orderedHeaders;
        final byte[][] derivedKeys;

        VerifiedBackup(long ownerUid, long createdAt, int recordCount, int fileCount,
                       PartSource[] orderedSources, Header[] orderedHeaders, byte[][] derivedKeys) {
            this.ownerUid = ownerUid;
            this.createdAt = createdAt;
            this.partCount = orderedSources.length;
            this.recordCount = recordCount;
            this.fileCount = fileCount;
            this.orderedSources = orderedSources;
            this.orderedHeaders = orderedHeaders;
            this.derivedKeys = derivedKeys;
        }

        @Override
        public void close() {
            for (byte[] k : derivedKeys) {
                if (k != null) {
                    Arrays.fill(k, (byte) 0);
                }
            }
        }
    }

    // ---- Recovery code (30 digits, 6 groups of 5, ~99.66 bits) ----------------------------------

    /** Generates 30 cryptographically random digits formatted in groups of 5 with hyphens. */
    public static String generateRecoveryCode() {
        StringBuilder raw = new StringBuilder(RECOVERY_CODE_DIGITS);
        for (int i = 0; i < RECOVERY_CODE_DIGITS; i++) {
            raw.append((char) ('0' + SECURE_RANDOM.nextInt(10)));
        }
        return formatRecoveryCode(raw.toString());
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
        if (fileBytes == null || fileBytes.length < HEADER_BYTES) {
            throw new BackupException(ErrorCode.CORRUPTED, "file too short");
        }
        return parseHeaderBytes(fileBytes, fileBytes.length);
    }

    public static Header parseHeaderFromSource(PartSource source) throws BackupException, IOException {
        if (source == null) {
            throw new BackupException(ErrorCode.CORRUPTED, "null part source");
        }
        long totalSize = source.size();
        if (totalSize < HEADER_BYTES + TAG_BYTES + TRAILER_BYTES) {
            throw new BackupException(ErrorCode.CORRUPTED, "file too short");
        }
        byte[] hdr = new byte[HEADER_BYTES];
        try (InputStream in = source.open()) {
            readFullyOrThrow(in, hdr, 0, HEADER_BYTES);
        }
        return parseHeaderBytes(hdr, totalSize);
    }

    private static Header parseHeaderBytes(byte[] headerBytes, long totalFileLength) throws BackupException {
        if (headerBytes == null || headerBytes.length < HEADER_BYTES
                || totalFileLength < HEADER_BYTES + TAG_BYTES + TRAILER_BYTES) {
            throw new BackupException(ErrorCode.CORRUPTED, "file too short");
        }
        if (headerBytes[0] != MAGIC[0] || headerBytes[1] != MAGIC[1]
                || headerBytes[2] != MAGIC[2] || headerBytes[3] != MAGIC[3]) {
            throw new BackupException(ErrorCode.CORRUPTED, "bad magic");
        }
        byte version = headerBytes[4];
        if (version != FORMAT_VERSION) {
            throw new BackupException(ErrorCode.UNSUPPORTED_VERSION, "unsupported version " + (version & 0xff));
        }
        ByteBuffer b = ByteBuffer.wrap(headerBytes, 5, HEADER_BYTES - 5);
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
        h.raw = Arrays.copyOf(headerBytes, HEADER_BYTES);

        if (h.memKiB < MIN_ARGON_MEM_KIB || h.memKiB > MAX_ARGON_MEM_KIB
                || h.iterations < MIN_ARGON_ITER || h.iterations > MAX_ARGON_ITER
                || h.parallelism < MIN_ARGON_PAR || h.parallelism > MAX_ARGON_PAR
                || h.partCount <= 0 || h.partIndex >= h.partCount) {
            throw new BackupException(ErrorCode.CORRUPTED, "invalid header parameters");
        }
        return h;
    }

    // ---- Streaming Writer (O(64 KiB) RAM) -------------------------------------------------------

    /**
     * Streams one encrypted {@code .spiderbackup} part directly into {@code out} with O(64 KiB) working RAM.
     * Caller owns closing {@code out}.
     */
    public static void sealPartStream(
            long ownerUid,
            long createdAt,
            StreamWriterFeed feed,
            String recoveryCode,
            KdfParams kdf,
            byte[] salt,
            byte[] backupId,
            int partIndex,
            int partCount,
            OutputStream out
    ) throws IOException {
        byte[] header = packHeader(kdf.memKiB, kdf.iterations, kdf.parallelism, partIndex, partCount, salt, backupId);
        byte[] key = deriveBackupKey(recoveryCode, header, kdf.memKiB, kdf.iterations, kdf.parallelism, salt);
        try {
            MessageDigest sha = sha256Digest();
            out.write(header);
            sha.update(header);

            ChunkedGcmOutputStream gcmOut = new ChunkedGcmOutputStream(out, sha, key, header);
            BlockZlibOutputStream zlibOut = new BlockZlibOutputStream(gcmOut);

            // Inner header: version(1) || ownerUid(8) || createdAt(8)
            zlibOut.write(INNER_VERSION);
            zlibOut.write(be64(ownerUid));
            zlibOut.write(be64(createdAt));

            byte[] ioBuf = new byte[FILE_IO_CHUNK_BYTES];
            ItemEmitter emitter = new ItemEmitter() {
                @Override
                public void emitChatSetting(ChatSetting cs) throws IOException {
                    if (cs == null) return;
                    byte[] frame = encodeChatSettingFrame(cs);
                    writeTlvHeader(zlibOut, TAG_CHAT_SETTING, frame.length);
                    zlibOut.write(frame);
                }

                @Override
                public void emitVerifiedDevice(VerifiedDevice vd) throws IOException {
                    if (vd == null) return;
                    byte[] frame = encodeVerifiedDeviceFrame(vd);
                    writeTlvHeader(zlibOut, TAG_VERIFIED_DEVICE, frame.length);
                    zlibOut.write(frame);
                }

                @Override
                public void emitRecord(SpiderArchiveCodec.Record rec) throws IOException {
                    if (rec == null) return;
                    byte[] packed = SpiderArchiveCodec.packRecord(rec);
                    writeTlvHeader(zlibOut, TAG_RECORD, packed.length);
                    zlibOut.write(packed);
                }

                @Override
                public void emitFile(FileEntrySource file) throws IOException {
                    if (file == null) return;
                    byte[] id = file.id();
                    if (id == null || id.length != 16) return;
                    try {
                        byte[] nameBytes = file.name() == null ? new byte[0] : file.name().getBytes(StandardCharsets.UTF_8);
                        if (nameBytes.length > 65535) {
                            nameBytes = Arrays.copyOf(nameBytes, 65535);
                        }
                        long dataSize = file.dataSize();
                        long frameLen = 16L + 1L + 2L + nameBytes.length + dataSize;
                        if (dataSize < 0 || frameLen > Integer.MAX_VALUE) {
                            throw new IOException("file blob exceeds single part frame limit");
                        }
                        writeTlvHeader(zlibOut, TAG_FILE_BLOB, (int) frameLen);
                        zlibOut.write(id);
                        zlibOut.write(file.category());
                        zlibOut.write((nameBytes.length >>> 8) & 0xff);
                        zlibOut.write(nameBytes.length & 0xff);
                        zlibOut.write(nameBytes);

                        long remaining = dataSize;
                        try (InputStream fin = file.openStream()) {
                            while (remaining > 0) {
                                int want = (int) Math.min(ioBuf.length, remaining);
                                int n = fin.read(ioBuf, 0, want);
                                if (n < 0) {
                                    throw new EOFException("file ended early while streaming backup");
                                }
                                if (n > 0) {
                                    zlibOut.write(ioBuf, 0, n);
                                    remaining -= n;
                                }
                            }
                        }
                    } finally {
                        file.onFinished();
                    }
                }
            };

            if (feed != null) {
                feed.writeItems(emitter);
            }

            // TAG_END
            writeTlvHeader(zlibOut, TAG_END, 0);

            // Flush final compressed block, write u32(0) terminator, zero-pad to paddedFileLength, finalize GCM + SHA-256
            zlibOut.finishAndPad();
            gcmOut.finish();
            byte[] trailer = sha.digest();
            out.write(trailer);
        } finally {
            Arrays.fill(key, (byte) 0);
        }
    }

    /**
     * Partitions {@code files} across 1..N buckets using known on-disk sizes so {@code partCount}
     * is exact up front without buffering payloads in RAM.
     */
    public static List<List<FileEntrySource>> partitionFilesForParts(
            long estimatedCoreBytes,
            List<FileEntrySource> files,
            long maxPartBytes
    ) {
        long limit = maxPartBytes > 0 ? maxPartBytes : DEFAULT_MAX_PART_BYTES;
        long budget = Math.max(64 * 1024L, (long) (limit * 0.85));
        List<List<FileEntrySource>> buckets = new ArrayList<>();
        List<FileEntrySource> current = new ArrayList<>();
        buckets.add(current);
        long curSize = Math.max(64L, estimatedCoreBytes);

        if (files != null) {
            for (FileEntrySource f : files) {
                if (f == null || f.id() == null || f.id().length != 16) continue;
                long fSize = Math.max(0L, f.dataSize()) + 64L;
                if (!current.isEmpty() && curSize + fSize > budget) {
                    current = new ArrayList<>();
                    buckets.add(current);
                    curSize = 64L;
                }
                current.add(f);
                curSize += fSize;
            }
        }
        return buckets;
    }

    // ---- Two-pass Streaming Reader (Pass 1 Verify -> Pass 2 Apply, 1x Argon2id per part) --------

    /**
     * Pass 1: fully verifies headers, SHA-256 trailers, Argon2id key, every AES-256-GCM chunk,
     * every zlib block, zero padding, TLV structure, and {@code expectedOwnerUid} across ALL parts
     * without retaining file blobs in RAM or touching any local database/files.
     */
    public static VerifiedBackup verifyBackupStream(
            List<PartSource> partSources,
            String recoveryCode,
            long expectedOwnerUid
    ) throws BackupException, IOException {
        if (partSources == null || partSources.isEmpty()) {
            throw new BackupException(ErrorCode.CORRUPTED, "no backup parts");
        }
        String norm = normalizeRecoveryCode(recoveryCode);
        if (norm == null) {
            throw new BackupException(ErrorCode.WRONG_CODE, "invalid recovery code format");
        }

        // 1. Parse headers & verify transport SHA-256 trailer on every supplied part BEFORE checking partCount / running Argon2id
        Header[] rawHeaders = new Header[partSources.size()];
        for (int i = 0; i < partSources.size(); i++) {
            rawHeaders[i] = parseHeaderFromSource(partSources.get(i));
            verifyPartTrailerStream(partSources.get(i));
        }

        Header firstHeader = rawHeaders[0];
        int expectedCount = firstHeader.partCount;
        if (partSources.size() != expectedCount) {
            throw new BackupException(ErrorCode.INCOMPLETE_PARTS,
                    "expected " + expectedCount + " parts, got " + partSources.size());
        }

        PartSource[] orderedSources = new PartSource[expectedCount];
        Header[] orderedHeaders = new Header[expectedCount];
        for (int i = 0; i < partSources.size(); i++) {
            Header h = rawHeaders[i];
            if (!Arrays.equals(h.backupId, firstHeader.backupId) || h.partCount != expectedCount) {
                throw new BackupException(ErrorCode.CORRUPTED, "mismatched backupId across parts");
            }
            if (orderedSources[h.partIndex] != null) {
                throw new BackupException(ErrorCode.CORRUPTED, "duplicate partIndex " + h.partIndex);
            }
            orderedSources[h.partIndex] = partSources.get(i);
            orderedHeaders[h.partIndex] = h;
        }

        byte[][] keys = new byte[expectedCount][];
        boolean success = false;
        try {
            long commonOwnerUid = 0;
            long commonCreatedAt = 0;
            int totalRecords = 0;
            int totalFiles = 0;

            // 2. Derive Argon2id key once per part and stream-verify all GCM chunks, zlib blocks, padding, and TLV
            for (int i = 0; i < expectedCount; i++) {
                Header h = orderedHeaders[i];
                byte[] key = deriveBackupKey(norm, h.raw, h.memKiB, h.iterations, h.parallelism, h.salt);
                keys[i] = key;
                PartStats stats = readAndProcessPartStream(orderedSources[i], h, key, expectedOwnerUid, null);
                if (i == 0) {
                    commonOwnerUid = stats.ownerUid;
                    commonCreatedAt = stats.createdAt;
                } else if (stats.ownerUid != commonOwnerUid) {
                    throw new BackupException(ErrorCode.CORRUPTED, "mismatched ownerUid across parts");
                }
                totalRecords += stats.recordCount;
                totalFiles += stats.fileCount;
            }
            success = true;
            return new VerifiedBackup(commonOwnerUid, commonCreatedAt, totalRecords, totalFiles,
                    orderedSources, orderedHeaders, keys);
        } finally {
            if (!success) {
                for (byte[] k : keys) {
                    if (k != null) Arrays.fill(k, (byte) 0);
                }
            }
        }
    }

    /**
     * Pass 2: streams already-verified parts into {@code sink} using cached keys (zero Argon2id calls).
     */
    public static void applyVerifiedBackupStream(VerifiedBackup verified, RestoreSink sink)
            throws BackupException, IOException {
        if (verified == null || sink == null) {
            throw new IllegalArgumentException("verified and sink required");
        }
        for (int i = 0; i < verified.partCount; i++) {
            readAndProcessPartStream(
                    verified.orderedSources[i],
                    verified.orderedHeaders[i],
                    verified.derivedKeys[i],
                    verified.ownerUid,
                    sink
            );
        }
    }

    // ---- In-memory convenience wrappers (backed by the exact same streaming codec) --------------

    public static byte[] sealSinglePart(Payload payload, String recoveryCode, KdfParams kdf) throws IOException {
        return sealSinglePart(payload, recoveryCode, kdf,
                SpiderCrypto.randomBytes(SALT_BYTES), SpiderCrypto.randomBytes(BACKUP_ID_BYTES), 0, 1);
    }

    public static byte[] sealSinglePart(
            Payload payload,
            String recoveryCode,
            KdfParams kdf,
            byte[] salt,
            byte[] backupId,
            int partIndex,
            int partCount
    ) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        sealPartStream(payload.ownerUid, payload.createdAt, emitter -> {
            for (ChatSetting cs : payload.chatSettings) {
                emitter.emitChatSetting(cs);
            }
            for (VerifiedDevice vd : payload.verifiedDevices) {
                emitter.emitVerifiedDevice(vd);
            }
            for (SpiderArchiveCodec.Record r : payload.records) {
                emitter.emitRecord(r);
            }
            for (FileBlob fb : payload.files) {
                if (fb == null || fb.id == null || fb.id.length != 16 || fb.data == null) continue;
                emitter.emitFile(bytesFileEntry(fb.id, fb.category, fb.name, fb.data));
            }
        }, recoveryCode, kdf, salt, backupId, partIndex, partCount, out);
        return out.toByteArray();
    }

    public static List<byte[]> sealMultiPart(Payload payload, String recoveryCode, KdfParams kdf, long maxPartBytes)
            throws IOException {
        List<FileEntrySource> fileSources = new ArrayList<>();
        for (FileBlob fb : payload.files) {
            if (fb == null || fb.id == null || fb.id.length != 16 || fb.data == null) continue;
            fileSources.add(bytesFileEntry(fb.id, fb.category, fb.name, fb.data));
        }
        List<List<FileEntrySource>> buckets = partitionFilesForParts(estimateCoreBytes(payload), fileSources, maxPartBytes);
        byte[] backupId = SpiderCrypto.randomBytes(BACKUP_ID_BYTES);
        List<byte[]> out = new ArrayList<>(buckets.size());
        for (int i = 0; i < buckets.size(); i++) {
            final int partIdx = i;
            final List<FileEntrySource> partFiles = buckets.get(i);
            byte[] salt = SpiderCrypto.randomBytes(SALT_BYTES);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            sealPartStream(payload.ownerUid, payload.createdAt, emitter -> {
                if (partIdx == 0) {
                    for (ChatSetting cs : payload.chatSettings) emitter.emitChatSetting(cs);
                    for (VerifiedDevice vd : payload.verifiedDevices) emitter.emitVerifiedDevice(vd);
                    for (SpiderArchiveCodec.Record r : payload.records) emitter.emitRecord(r);
                }
                for (FileEntrySource f : partFiles) {
                    emitter.emitFile(f);
                }
            }, recoveryCode, kdf, salt, backupId, i, buckets.size(), bos);
            out.add(bos.toByteArray());
        }
        return out;
    }

    public static Payload openSinglePart(byte[] fileBytes, String recoveryCode, long expectedOwnerUid)
            throws BackupException {
        List<PartSource> sources = new ArrayList<>(1);
        sources.add(bytesPartSource(fileBytes));
        return openSourcesToPayload(sources, recoveryCode, expectedOwnerUid);
    }

    public static Payload openMultiPart(List<byte[]> partFiles, String recoveryCode, long expectedOwnerUid)
            throws BackupException {
        if (partFiles == null || partFiles.isEmpty()) {
            throw new BackupException(ErrorCode.CORRUPTED, "no backup parts");
        }
        List<PartSource> sources = new ArrayList<>(partFiles.size());
        for (byte[] pf : partFiles) {
            sources.add(bytesPartSource(pf));
        }
        return openSourcesToPayload(sources, recoveryCode, expectedOwnerUid);
    }

    private static Payload openSourcesToPayload(
            List<PartSource> sources,
            String recoveryCode,
            long expectedOwnerUid
    ) throws BackupException {
        try (VerifiedBackup verified = verifyBackupStream(sources, recoveryCode, expectedOwnerUid)) {
            Payload merged = new Payload();
            merged.ownerUid = verified.ownerUid;
            merged.createdAt = verified.createdAt;
            final ByteArrayOutputStream[] curFileBuf = new ByteArrayOutputStream[1];
            applyVerifiedBackupStream(verified, new RestoreSink() {
                @Override
                public void onChatSetting(ChatSetting cs) {
                    merged.chatSettings.add(cs);
                }

                @Override
                public void onVerifiedDevice(VerifiedDevice vd) {
                    merged.verifiedDevices.add(vd);
                }

                @Override
                public void onRecord(SpiderArchiveCodec.Record rec) {
                    merged.records.add(rec);
                }

                @Override
                public OutputStream openFileSink(byte[] id, byte category, String name, long dataSize) {
                    curFileBuf[0] = new ByteArrayOutputStream((int) Math.min(dataSize, 1024 * 1024));
                    return curFileBuf[0];
                }

                @Override
                public void onFileCommitted(byte[] id, byte category, String name) {
                    FileBlob fb = new FileBlob();
                    fb.id = id;
                    fb.category = category;
                    fb.name = name;
                    fb.data = curFileBuf[0].toByteArray();
                    curFileBuf[0] = null;
                    merged.files.add(fb);
                }
            });
            return merged;
        } catch (IOException e) {
            throw new BackupException(ErrorCode.CORRUPTED, "io error: " + e.getMessage());
        }
    }

    public static FileEntrySource bytesFileEntry(byte[] id, byte category, String name, byte[] data) {
        return new FileEntrySource() {
            @Override
            public byte[] id() {
                return id;
            }

            @Override
            public byte category() {
                return category;
            }

            @Override
            public String name() {
                return name == null ? "" : name;
            }

            @Override
            public long dataSize() {
                return data == null ? 0 : data.length;
            }

            @Override
            public InputStream openStream() {
                return new ByteArrayInputStream(data == null ? new byte[0] : data);
            }
        };
    }

    public static FileEntrySource diskFileEntry(byte[] id, byte category, String name, File file, boolean deleteAfter) {
        final long fixedSize = file.length();
        return new FileEntrySource() {
            @Override
            public byte[] id() {
                return id;
            }

            @Override
            public byte category() {
                return category;
            }

            @Override
            public String name() {
                return name == null ? "" : name;
            }

            @Override
            public long dataSize() {
                return fixedSize;
            }

            @Override
            public InputStream openStream() throws IOException {
                return new FileInputStream(file);
            }

            @Override
            public void onFinished() {
                if (deleteAfter && file.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    file.delete();
                }
            }
        };
    }

    // ---- Internal streaming engines -------------------------------------------------------------

    private static final class PartStats {
        long ownerUid;
        long createdAt;
        int recordCount;
        int fileCount;
    }

    private static void verifyPartTrailerStream(PartSource src) throws BackupException, IOException {
        long totalLen = src.size();
        if (totalLen < HEADER_BYTES + TAG_BYTES + TRAILER_BYTES) {
            throw new BackupException(ErrorCode.CORRUPTED, "file too short");
        }
        long payloadEnd = totalLen - TRAILER_BYTES;
        MessageDigest sha = sha256Digest();
        byte[] buf = new byte[CHUNK_BYTES];
        byte[] expectedTrailer = new byte[TRAILER_BYTES];
        try (InputStream in = src.open()) {
            long rem = payloadEnd;
            while (rem > 0) {
                int want = (int) Math.min(buf.length, rem);
                int n = in.read(buf, 0, want);
                if (n < 0) {
                    throw new BackupException(ErrorCode.CORRUPTED, "unexpected EOF while hashing");
                }
                sha.update(buf, 0, n);
                rem -= n;
            }
            readFullyOrCorrupted(in, expectedTrailer, 0, TRAILER_BYTES);
            if (in.read() != -1) {
                throw new BackupException(ErrorCode.CORRUPTED, "trailing bytes after trailer");
            }
        }
        byte[] actual = sha.digest();
        if (!MessageDigest.isEqual(expectedTrailer, actual)) {
            throw new BackupException(ErrorCode.CORRUPTED, "checksum mismatch");
        }
    }

    private static PartStats readAndProcessPartStream(
            PartSource src,
            Header h,
            byte[] key,
            long expectedOwnerUid,
            RestoreSink sink
    ) throws BackupException, IOException {
        long totalLen = src.size();
        long payloadEnd = totalLen - TRAILER_BYTES;
        long cipherLen = payloadEnd - HEADER_BYTES;
        long plainLen = SpiderFile.plainLength(cipherLen);
        if (plainLen < 4) {
            throw new BackupException(ErrorCode.CORRUPTED, "invalid ciphertext length");
        }

        try (InputStream rawIn = src.open()) {
            // Skip 48-byte header (already validated & bound as AAD)
            skipExactOrCorrupted(rawIn, HEADER_BYTES);

            ChunkedGcmInputStream gcmIn = new ChunkedGcmInputStream(rawIn, key, h.raw, cipherLen, plainLen);
            BlockZlibInputStream plainIn = new BlockZlibInputStream(gcmIn, plainLen);

            // Inner header: version(1) || ownerUid(8) || createdAt(8)
            byte[] innerHdr = new byte[17];
            readExactPlain(plainIn, innerHdr, 0, 17);
            if (innerHdr[0] != INNER_VERSION) {
                throw new BackupException(ErrorCode.UNSUPPORTED_VERSION,
                        "unsupported inner version " + (innerHdr[0] & 0xff));
            }
            ByteBuffer hb = ByteBuffer.wrap(innerHdr, 1, 16);
            PartStats stats = new PartStats();
            stats.ownerUid = hb.getLong();
            stats.createdAt = hb.getLong();
            if (expectedOwnerUid != 0 && stats.ownerUid != expectedOwnerUid) {
                throw new BackupException(ErrorCode.WRONG_ACCOUNT, "backup belongs to another account");
            }

            byte[] tlvHdr = new byte[5];
            byte[] ioBuf = new byte[FILE_IO_CHUNK_BYTES];
            boolean sawEnd = false;
            while (true) {
                readExactPlain(plainIn, tlvHdr, 0, 5);
                byte tag = tlvHdr[0];
                int len = ByteBuffer.wrap(tlvHdr, 1, 4).getInt();
                if (len < 0) {
                    throw new BackupException(ErrorCode.CORRUPTED, "negative TLV length");
                }
                if (tag == TAG_END) {
                    if (len != 0) {
                        throw new BackupException(ErrorCode.CORRUPTED, "non-empty TAG_END");
                    }
                    sawEnd = true;
                    break;
                } else if (tag == TAG_CHAT_SETTING) {
                    if (len < 15 || len > MAX_METADATA_FRAME_BYTES) {
                        throw new BackupException(ErrorCode.CORRUPTED, "malformed chat setting");
                    }
                    byte[] frame = new byte[len];
                    readExactPlain(plainIn, frame, 0, len);
                    ChatSetting cs = decodeChatSettingFrame(frame);
                    if (sink != null) {
                        sink.onChatSetting(cs);
                    }
                } else if (tag == TAG_VERIFIED_DEVICE) {
                    if (len < 29 || len > MAX_METADATA_FRAME_BYTES) {
                        throw new BackupException(ErrorCode.CORRUPTED, "malformed verified device");
                    }
                    byte[] frame = new byte[len];
                    readExactPlain(plainIn, frame, 0, len);
                    VerifiedDevice vd = decodeVerifiedDeviceFrame(frame);
                    if (sink != null) {
                        sink.onVerifiedDevice(vd);
                    }
                } else if (tag == TAG_RECORD) {
                    if (len == 0 || len > MAX_METADATA_FRAME_BYTES) {
                        throw new BackupException(ErrorCode.CORRUPTED, "malformed archive record length");
                    }
                    byte[] frame = new byte[len];
                    readExactPlain(plainIn, frame, 0, len);
                    SpiderArchiveCodec.Record rec = SpiderArchiveCodec.unpackRecord(frame);
                    if (rec == null) {
                        throw new BackupException(ErrorCode.CORRUPTED, "malformed archive record");
                    }
                    stats.recordCount++;
                    if (sink != null) {
                        sink.onRecord(rec);
                    }
                } else if (tag == TAG_FILE_BLOB) {
                    if (len < 19) {
                        throw new BackupException(ErrorCode.CORRUPTED, "malformed file blob");
                    }
                    byte[] fh = new byte[19];
                    readExactPlain(plainIn, fh, 0, 19);
                    byte[] id = Arrays.copyOf(fh, 16);
                    byte category = fh[16];
                    int nameLen = ((fh[17] & 0xff) << 8) | (fh[18] & 0xff);
                    if (len - 19 < nameLen) {
                        throw new BackupException(ErrorCode.CORRUPTED, "malformed file name length");
                    }
                    byte[] nameBytes = new byte[nameLen];
                    if (nameLen > 0) {
                        readExactPlain(plainIn, nameBytes, 0, nameLen);
                    }
                    String name = new String(nameBytes, StandardCharsets.UTF_8);
                    long dataSize = (long) len - 19L - nameLen;
                    stats.fileCount++;

                    OutputStream fileOut = sink != null ? sink.openFileSink(id, category, name, dataSize) : null;
                    boolean fileOk = false;
                    try {
                        long rem = dataSize;
                        while (rem > 0) {
                            int want = (int) Math.min(ioBuf.length, rem);
                            readExactPlain(plainIn, ioBuf, 0, want);
                            if (fileOut != null) {
                                fileOut.write(ioBuf, 0, want);
                            }
                            rem -= want;
                        }
                        if (fileOut != null) {
                            fileOut.flush();
                            fileOut.close();
                            fileOut = null;
                        }
                        fileOk = true;
                        if (sink != null) {
                            sink.onFileCommitted(id, category, name);
                        }
                    } finally {
                        if (fileOut != null) {
                            try {
                                fileOut.close();
                            } catch (IOException ignored) {
                            }
                        }
                        if (!fileOk && sink != null) {
                            sink.onFileAborted(id);
                        }
                    }
                } else {
                    // Forward-compatible skip of unknown future tags without allocating
                    long rem = len;
                    while (rem > 0) {
                        int want = (int) Math.min(ioBuf.length, rem);
                        readExactPlain(plainIn, ioBuf, 0, want);
                        rem -= want;
                    }
                }
            }
            if (!sawEnd) {
                throw new BackupException(ErrorCode.CORRUPTED, "missing TAG_END");
            }
            // Verify zero trailing uncompressed bytes AND verify u32(0) block terminator + exact zero padding!
            plainIn.verifyExactEndAndPadding();
            return stats;
        }
    }

    /** Accumulates up to 64 KiB of ciphertext plaintext and encrypts each chunk on the fly with 1-byte lookahead for `last`. */
    private static final class ChunkedGcmOutputStream extends OutputStream {
        private final OutputStream out;
        private final MessageDigest sha;
        private final byte[] key;
        private final byte[] headerAad;
        private final byte[] buf = new byte[CHUNK_BYTES];
        private int filled = 0;
        private long chunkIndex = 0;
        private boolean finished = false;

        ChunkedGcmOutputStream(OutputStream out, MessageDigest sha, byte[] key, byte[] headerAad) {
            this.out = out;
            this.sha = sha;
            this.key = key;
            this.headerAad = headerAad;
        }

        @Override
        public void write(int b) throws IOException {
            if (filled == CHUNK_BYTES) {
                flushChunk(false);
            }
            buf[filled++] = (byte) b;
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            int pos = off;
            int rem = len;
            while (rem > 0) {
                if (filled == CHUNK_BYTES) {
                    flushChunk(false);
                }
                int take = Math.min(CHUNK_BYTES - filled, rem);
                System.arraycopy(b, pos, buf, filled, take);
                filled += take;
                pos += take;
                rem -= take;
            }
        }

        void finish() throws IOException {
            if (finished) return;
            finished = true;
            flushChunk(true);
        }

        private void flushChunk(boolean last) throws IOException {
            byte[] ct;
            try {
                ct = gcmChunk(Cipher.ENCRYPT_MODE, key, chunkIndex++, last, headerAad, buf, 0, filled);
            } catch (AEADBadTagException e) {
                throw new IllegalStateException(e);
            }
            out.write(ct);
            sha.update(ct);
            filled = 0;
        }
    }

    /** Compresses incoming bytes in independent 64 KiB zlib blocks: [be32 compLen][zlibBytes]... [be32 0] + zero padding. */
    private static final class BlockZlibOutputStream extends OutputStream {
        private final OutputStream out;
        private final byte[] rawBuf = new byte[RAW_BLOCK_BYTES];
        private final byte[] compScratch = new byte[MAX_COMP_BLOCK_BYTES];
        private int filled = 0;
        private long bytesEmitted = 0;

        BlockZlibOutputStream(OutputStream out) {
            this.out = out;
        }

        @Override
        public void write(int b) throws IOException {
            rawBuf[filled++] = (byte) b;
            if (filled == RAW_BLOCK_BYTES) {
                flushBlock();
            }
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            int pos = off;
            int rem = len;
            while (rem > 0) {
                int take = Math.min(RAW_BLOCK_BYTES - filled, rem);
                System.arraycopy(b, pos, rawBuf, filled, take);
                filled += take;
                pos += take;
                rem -= take;
                if (filled == RAW_BLOCK_BYTES) {
                    flushBlock();
                }
            }
        }

        private void flushBlock() throws IOException {
            if (filled == 0) return;
            Deflater def = new Deflater(Deflater.DEFAULT_COMPRESSION, false);
            int compLen;
            try {
                def.setInput(rawBuf, 0, filled);
                def.finish();
                compLen = 0;
                while (!def.finished()) {
                    int n = def.deflate(compScratch, compLen, compScratch.length - compLen);
                    if (n == 0) {
                        throw new IOException("deflate buffer overflow");
                    }
                    compLen += n;
                }
            } finally {
                def.end();
            }
            out.write(be32(compLen));
            out.write(compScratch, 0, compLen);
            bytesEmitted += 4L + compLen;
            filled = 0;
        }

        void finishAndPad() throws IOException {
            if (filled > 0) {
                flushBlock();
            }
            // Write u32(0) block-stream terminator
            out.write(be32(0));
            bytesEmitted += 4L;

            long paddedLen = SpiderFile.paddedLength(bytesEmitted);
            long padRem = paddedLen - bytesEmitted;
            if (padRem > 0) {
                byte[] zeros = new byte[Math.min(FILE_IO_CHUNK_BYTES, (int) Math.min(padRem, Integer.MAX_VALUE))];
                while (padRem > 0) {
                    int chunk = (int) Math.min(zeros.length, padRem);
                    out.write(zeros, 0, chunk);
                    padRem -= chunk;
                }
            }
        }
    }

    /** Decrypts AES-256-GCM 64 KiB chunks lazily from an InputStream. */
    private static final class ChunkedGcmInputStream {
        private final InputStream in;
        private final byte[] key;
        private final byte[] headerAad;
        private final long totalChunks;
        private long cipherRem;
        private long chunkIndex = 0;
        private final byte[] cipherBuf = new byte[CHUNK_BYTES + TAG_BYTES];
        private byte[] plainBuf = new byte[0];
        private int plainPos = 0;
        private int plainLen = 0;
        private long totalPlainRead = 0;

        ChunkedGcmInputStream(InputStream in, byte[] key, byte[] headerAad, long cipherLen, long expectedPlainLen) {
            this.in = in;
            this.key = key;
            this.headerAad = headerAad;
            this.cipherRem = cipherLen;
            this.totalChunks = SpiderFile.chunkCount(expectedPlainLen);
        }

        long bytesRead() {
            return totalPlainRead;
        }

        int read(byte[] dst, int off, int len) throws BackupException, IOException {
            if (len == 0) return 0;
            if (plainPos >= plainLen) {
                if (!refill()) return -1;
            }
            int take = Math.min(len, plainLen - plainPos);
            System.arraycopy(plainBuf, plainPos, dst, off, take);
            plainPos += take;
            totalPlainRead += take;
            return take;
        }

        void readExact(byte[] dst, int off, int len) throws BackupException, IOException {
            int p = off;
            int rem = len;
            while (rem > 0) {
                int n = read(dst, p, rem);
                if (n < 0) {
                    throw new BackupException(ErrorCode.CORRUPTED, "unexpected EOF in encrypted stream");
                }
                p += n;
                rem -= n;
            }
        }

        private boolean refill() throws BackupException, IOException {
            if (chunkIndex >= totalChunks) {
                return false;
            }
            boolean last = (chunkIndex == totalChunks - 1);
            int cLen = last ? (int) cipherRem : (CHUNK_BYTES + TAG_BYTES);
            if (cLen < TAG_BYTES || cLen > cipherBuf.length) {
                throw new BackupException(ErrorCode.CORRUPTED, "invalid chunk ciphertext length");
            }
            readFullyOrCorrupted(in, cipherBuf, 0, cLen);
            cipherRem -= cLen;
            try {
                plainBuf = gcmChunk(Cipher.DECRYPT_MODE, key, chunkIndex++, last, headerAad, cipherBuf, 0, cLen);
            } catch (AEADBadTagException e) {
                throw new BackupException(ErrorCode.WRONG_CODE, "wrong recovery code");
            }
            plainPos = 0;
            plainLen = plainBuf.length;
            return true;
        }
    }

    /** Decompresses length-prefixed 64 KiB zlib blocks on demand and strictly validates trailing zero padding. */
    private static final class BlockZlibInputStream {
        private final ChunkedGcmInputStream gcmIn;
        private final long totalPaddedLen;
        private final byte[] compBuf = new byte[MAX_COMP_BLOCK_BYTES];
        private final byte[] rawBuf = new byte[RAW_BLOCK_BYTES];
        private final byte[] lenBuf = new byte[4];
        private int rawPos = 0;
        private int rawLen = 0;
        private boolean sawZeroTerminator = false;

        BlockZlibInputStream(ChunkedGcmInputStream gcmIn, long totalPaddedLen) {
            this.gcmIn = gcmIn;
            this.totalPaddedLen = totalPaddedLen;
        }

        int read(byte[] dst, int off, int len) throws BackupException, IOException {
            if (len == 0) return 0;
            if (rawPos >= rawLen) {
                if (!refillBlock()) return -1;
            }
            int take = Math.min(len, rawLen - rawPos);
            System.arraycopy(rawBuf, rawPos, dst, off, take);
            rawPos += take;
            return take;
        }

        private boolean refillBlock() throws BackupException, IOException {
            if (sawZeroTerminator) return false;
            gcmIn.readExact(lenBuf, 0, 4);
            int compLen = ByteBuffer.wrap(lenBuf).getInt();
            if (compLen == 0) {
                sawZeroTerminator = true;
                return false;
            }
            if (compLen < 0 || compLen > MAX_COMP_BLOCK_BYTES) {
                throw new BackupException(ErrorCode.CORRUPTED, "invalid compressed block size");
            }
            gcmIn.readExact(compBuf, 0, compLen);

            Inflater inf = new Inflater(false);
            try {
                inf.setInput(compBuf, 0, compLen);
                int outPos = 0;
                while (!inf.finished()) {
                    int n = inf.inflate(rawBuf, outPos, rawBuf.length - outPos);
                    if (n == 0) {
                        if (inf.needsDictionary() || inf.needsInput()) {
                            throw new BackupException(ErrorCode.CORRUPTED, "truncated zlib block");
                        }
                        throw new BackupException(ErrorCode.CORRUPTED, "zlib block exceeds 64 KiB");
                    }
                    outPos += n;
                }
                if (inf.getRemaining() != 0 || outPos == 0) {
                    throw new BackupException(ErrorCode.CORRUPTED, "malformed zlib block");
                }
                rawPos = 0;
                rawLen = outPos;
                return true;
            } catch (DataFormatException e) {
                throw new BackupException(ErrorCode.CORRUPTED, "decompression failed");
            } finally {
                inf.end();
            }
        }

        void verifyExactEndAndPadding() throws BackupException, IOException {
            // No unread uncompressed bytes may remain after TAG_END
            if (rawPos < rawLen) {
                throw new BackupException(ErrorCode.CORRUPTED, "trailing data after TAG_END");
            }
            if (!sawZeroTerminator) {
                if (refillBlock()) {
                    throw new BackupException(ErrorCode.CORRUPTED, "extra compressed block after TAG_END");
                }
            }
            long unpaddedEnd = gcmIn.bytesRead();
            if (SpiderFile.paddedLength(unpaddedEnd) != totalPaddedLen) {
                throw new BackupException(ErrorCode.CORRUPTED, "invalid padded length");
            }
            long padRem = totalPaddedLen - unpaddedEnd;
            byte[] scratch = new byte[4096];
            while (padRem > 0) {
                int want = (int) Math.min(scratch.length, padRem);
                gcmIn.readExact(scratch, 0, want);
                for (int i = 0; i < want; i++) {
                    if (scratch[i] != 0) {
                        throw new BackupException(ErrorCode.CORRUPTED, "non-zero padding");
                    }
                }
                padRem -= want;
            }
            // Ensure GCM stream is completely exhausted
            if (gcmIn.read(scratch, 0, 1) != -1) {
                throw new BackupException(ErrorCode.CORRUPTED, "unexpected extra plaintext bytes");
            }
        }
    }

    // ---- Frame codecs & low-level helpers -------------------------------------------------------

    private static byte[] encodeChatSettingFrame(ChatSetting cs) {
        int topicCount = cs.plainTopics == null ? 0 : Math.min(65535, cs.plainTopics.size());
        ByteBuffer b = ByteBuffer.allocate(8 + 4 + 1 + 2 + topicCount * 8);
        b.putLong(cs.dialogId);
        b.putInt(cs.flags);
        b.put(cs.notifyMode);
        b.putShort((short) topicCount);
        for (int i = 0; i < topicCount; i++) {
            b.putLong(cs.plainTopics.get(i));
        }
        return b.array();
    }

    private static ChatSetting decodeChatSettingFrame(byte[] frame) throws BackupException {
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
        return cs;
    }

    private static byte[] encodeVerifiedDeviceFrame(VerifiedDevice vd) {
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
        return b.array();
    }

    private static VerifiedDevice decodeVerifiedDeviceFrame(byte[] frame) throws BackupException {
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
        return vd;
    }

    private static void readExactPlain(BlockZlibInputStream in, byte[] dst, int off, int len)
            throws BackupException, IOException {
        int p = off;
        int rem = len;
        while (rem > 0) {
            int n = in.read(dst, p, rem);
            if (n < 0) {
                throw new BackupException(ErrorCode.CORRUPTED, "truncated inner TLV stream");
            }
            p += n;
            rem -= n;
        }
    }

    private static void readFullyOrThrow(InputStream in, byte[] dst, int off, int len) throws IOException {
        int p = off;
        int rem = len;
        while (rem > 0) {
            int n = in.read(dst, p, rem);
            if (n < 0) throw new EOFException("unexpected EOF");
            p += n;
            rem -= n;
        }
    }

    private static void readFullyOrCorrupted(InputStream in, byte[] dst, int off, int len)
            throws BackupException, IOException {
        int p = off;
        int rem = len;
        while (rem > 0) {
            int n = in.read(dst, p, rem);
            if (n < 0) {
                throw new BackupException(ErrorCode.CORRUPTED, "unexpected EOF");
            }
            p += n;
            rem -= n;
        }
    }

    private static void skipExactOrCorrupted(InputStream in, long count) throws BackupException, IOException {
        byte[] buf = new byte[64];
        long rem = count;
        while (rem > 0) {
            int want = (int) Math.min(buf.length, rem);
            int n = in.read(buf, 0, want);
            if (n < 0) {
                throw new BackupException(ErrorCode.CORRUPTED, "unexpected EOF while skipping header");
            }
            rem -= n;
        }
    }

    private static long estimateCoreBytes(Payload p) {
        long sum = 64;
        for (SpiderArchiveCodec.Record r : p.records) {
            sum += 128 + (r.body == null ? 0 : r.body.length);
        }
        sum += p.chatSettings.size() * 64L + p.verifiedDevices.size() * 128L;
        return sum;
    }

    private static void writeTlvHeader(OutputStream out, byte tag, int len) throws IOException {
        out.write(tag);
        out.write(be32(len));
    }

    private static byte[] be32(int v) {
        return ByteBuffer.allocate(4).putInt(v).array();
    }

    private static byte[] be64(long v) {
        return ByteBuffer.allocate(8).putLong(v).array();
    }

    private static byte[] gcmChunk(int mode, byte[] key, long index, boolean last, byte[] aad, byte[] in, int off, int len)
            throws AEADBadTagException {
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

    private static MessageDigest sha256Digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
