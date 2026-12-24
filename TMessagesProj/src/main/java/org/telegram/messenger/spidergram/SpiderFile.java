/*
 * Spidergram: end-to-end encryption for chosen Telegram group chats.
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram;

import java.io.BufferedOutputStream;
import java.io.Closeable;
import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.InflaterOutputStream;

import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Encryption of attached files (photos, videos, voice, stickers, documents). Pure Java, so it can
 * be tested on a desktop JVM.
 *
 * <pre>
 * file key   = 32 random bytes, a new one for every upload, sent inside the encrypted caption
 * padded     = file || 0x00 * (paddedLength(size) - size)
 * ciphertext = chunk_0 || chunk_1 || ... || chunk_n
 * chunk_i    = AES-256-GCM(file key, nonce_i, padded[i*64 KiB .. +64 KiB], aad) incl. 16-byte tag
 * nonce_i    = last(1) || 0x000000 || be64(i)      last = 1 only for the final chunk
 * aad        = "spidergram/file/1"
 * </pre>
 *
 * This is the STREAM construction (Hoang, Reyhanitabar, Rogaway, Vizar 2015): every chunk is
 * authenticated on its own, so the file can be decrypted in one pass with constant memory, and
 * because the position and the "final chunk" flag are part of the nonce, the server cannot
 * reorder, drop, duplicate or cut off chunks without the decryption failing. A key is used for one
 * file only, so the counter nonces never repeat; the encryptor also refuses to encrypt a chunk
 * twice.
 *
 * The size is padded up to the next of a fixed series of sizes, each about 5% above the previous
 * one (as Signal does), so the server cannot recognize a known file, e.g. a sticker or GIF from
 * its catalogue, by its exact size. The real size travels in the encrypted caption; the padding
 * must be zeros and is cut off after decryption.
 *
 * A file that gets at least a tenth smaller without any loss (texts, tables, code, drawings, 3D
 * models; photos, videos, music and office files are compressed already) is deflated first, and the
 * deflated copy is what is encrypted. Every file is compressed on its own, as a whole and before the
 * padding, so nothing an outsider could choose is ever compressed together with something secret.
 */
public final class SpiderFile {

    public static final int KEY_BYTES = 32;
    public static final int CHUNK = 64 * 1024;
    public static final int TAG = 16;
    private static final int NONCE = 12;
    private static final long MIN_PADDED = 541;
    private static final byte[] AAD = "spidergram/file/1".getBytes(StandardCharsets.US_ASCII);

    private SpiderFile() {
    }

    public static final class AuthenticationException extends Exception {
        public AuthenticationException(String message) {
            super(message);
        }
    }

    // ---- sizes ----------------------------------------------------------------------------------

    /** Size after padding: the smallest of 541, then +5% each step (integer arithmetic, same on every device). */
    public static long paddedLength(long length) {
        if (length < 0) {
            throw new IllegalArgumentException("negative length");
        }
        long bucket = MIN_PADDED;
        while (bucket < length) {
            bucket += Math.max(1, bucket / 20);
        }
        return bucket;
    }

    /** Size on the server of a file of this size. */
    public static long encryptedLength(long length) {
        return cipherLength(paddedLength(length));
    }

    /** The longest file whose ciphertext is not longer than this. */
    static long largestFor(long cipherLimit) {
        long bucket = MIN_PADDED;
        while (true) {
            long next = bucket + Math.max(1, bucket / 20);
            if (cipherLength(next) > cipherLimit) {
                return bucket;
            }
            bucket = next;
        }
    }

    static long chunkCount(long plainLength) {
        return plainLength == 0 ? 1 : (plainLength + CHUNK - 1) / CHUNK;
    }

    static long cipherLength(long plainLength) {
        if (plainLength < 0) {
            throw new IllegalArgumentException("negative length");
        }
        return plainLength + chunkCount(plainLength) * TAG;
    }

    /** Padded plaintext length of a well-formed ciphertext of this length, or -1 if there is none. */
    static long plainLength(long cipherLength) {
        if (cipherLength < TAG) {
            return -1;
        }
        long full = CHUNK + TAG;
        long chunks = (cipherLength + full - 1) / full;
        long plain = cipherLength - chunks * TAG;
        if (plain < 0 || chunkCount(plain) != chunks) {
            return -1;
        }
        return plain;
    }

    static byte[] nonce(long index, boolean last) {
        byte[] n = new byte[NONCE];
        n[0] = (byte) (last ? 1 : 0);
        for (int i = 0; i < 8; i++) {
            n[NONCE - 1 - i] = (byte) (index >>> (8 * i));
        }
        return n;
    }

    private static Cipher cipher(int mode, byte[] key, long index, boolean last) throws GeneralSecurityException {
        if (key == null || key.length != KEY_BYTES) {
            throw new IllegalArgumentException("bad key");
        }
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(mode, new SecretKeySpec(key, "AES"), new GCMParameterSpec(TAG * 8, nonce(index, last)));
        c.updateAAD(AAD);
        return c;
    }

    // ---- compression (before encryption) --------------------------------------------------------

    private static final int SAMPLE = 128 * 1024;
    private static final long MIN_PACK = 1024;
    private static final long MAX_PACK = 200L * 1024 * 1024;
    private static final long HARD_PACK = 20L * 1024 * 1024;

    /** Whether deflating a file could save a tenth of it, tried on three pieces. */
    static boolean compressible(File file) throws IOException {
        long length = file.length();
        if (length < MIN_PACK || length > MAX_PACK) {
            return false;
        }
        Deflater deflater = new Deflater(Deflater.BEST_SPEED);
        try (RandomAccessFile in = new RandomAccessFile(file, "r")) {
            byte[] piece = new byte[(int) Math.min(SAMPLE, length)];
            byte[] out = new byte[8192];
            long before = 0;
            long after = 0;
            for (int i = 0; i < (length > SAMPLE ? 3 : 1); i++) {
                in.seek((length - piece.length) * i / 2);
                in.readFully(piece);
                deflater.reset();
                deflater.setInput(piece);
                deflater.finish();
                while (!deflater.finished()) {
                    after += deflater.deflate(out);
                }
                before += piece.length;
            }
            return after < before / 10 * 9;
        } finally {
            deflater.end();
        }
    }

    /** Writes a deflated copy of the file; false (and no copy) if it would not save a tenth. */
    public static boolean pack(File file, File packed) throws IOException {
        if (!compressible(file)) {
            return false;
        }
        boolean ok = false;
        long length = file.length();
        Deflater deflater = new Deflater(length <= HARD_PACK ? Deflater.BEST_COMPRESSION : Deflater.DEFAULT_COMPRESSION);
        try {
            long done = 0;
            try (InputStream in = new FileInputStream(file);
                 OutputStream out = new DeflaterOutputStream(new BufferedOutputStream(new FileOutputStream(packed), CHUNK), deflater, CHUNK)) {
                byte[] buf = new byte[CHUNK];
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                    done += n;
                }
            }
            ok = done == length && file.length() == length && packed.length() < length / 10 * 9;
            return ok;
        } finally {
            deflater.end();
            if (!ok) {
                //noinspection ResultOfMethodCallIgnored
                packed.delete();
            }
        }
    }

    /** Never writes more than the sender said the file has. */
    private static final class Limited extends OutputStream {
        private final OutputStream out;
        private long left;

        Limited(OutputStream out, long left) {
            this.out = out;
            this.left = left;
        }

        @Override
        public void write(int b) throws IOException {
            write(new byte[]{(byte) b}, 0, 1);
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            if ((left -= len) < 0) {
                throw new IOException("larger than announced");
            }
            out.write(b, off, len);
        }

        @Override
        public void flush() throws IOException {
            out.flush();
        }

        @Override
        public void close() throws IOException {
            out.close();
        }
    }

    // ---- encryption (upload) --------------------------------------------------------------------

    /**
     * The ciphertext of a plaintext file as a read-only stream, produced chunk by chunk while it is
     * read, so nothing is written to disk. Reads must move forward: going back to a chunk that was
     * already encrypted fails instead of encrypting it again, so a changed file can never make the
     * same key and nonce encrypt two different plaintexts.
     */
    public static final class Encryptor implements Closeable {
        private final RandomAccessFile plain;
        private final byte[] key;
        private final long fileLength;
        private final long offset;
        private final long plainLength;
        private final long paddedLength;
        private final long cipherLength;
        private long position;
        private long cachedIndex = -1;
        private byte[] cached;
        private long highestIndex = -1;

        public Encryptor(File file, byte[] key) throws IOException {
            this(file, 0, -1, key);
        }

        /** Only a piece of the file: length bytes from offset on (-1: up to the end). */
        public Encryptor(File file, long offset, long length, byte[] key) throws IOException {
            if (key == null || key.length != KEY_BYTES) {
                throw new IllegalArgumentException("bad key");
            }
            this.plain = new RandomAccessFile(file, "r");
            this.fileLength = plain.length();
            if (offset < 0 || offset > fileLength || length > fileLength - offset) {
                plain.close();
                throw new IOException("no such piece");
            }
            this.key = key.clone();
            this.offset = offset;
            this.plainLength = length < 0 ? fileLength - offset : length;
            this.paddedLength = paddedLength(plainLength);
            this.cipherLength = SpiderFile.cipherLength(paddedLength);
        }

        /** The real size of the file (without padding). */
        public long plainLength() {
            return plainLength;
        }

        /** The size of the ciphertext. */
        public long length() {
            return cipherLength;
        }

        public void seek(long pos) throws IOException {
            if (pos < 0 || pos > cipherLength) {
                throw new IOException("seek out of range");
            }
            position = pos;
        }

        /** Reads up to len bytes; fewer only at the end. Returns -1 at the end. */
        public int read(byte[] dst, int off, int len) throws IOException {
            if (position >= cipherLength) {
                return -1;
            }
            int total = 0;
            while (total < len && position < cipherLength) {
                long index = position / (CHUNK + TAG);
                byte[] chunk = chunk(index);
                int inChunk = (int) (position - index * (CHUNK + TAG));
                int n = Math.min(len - total, chunk.length - inChunk);
                System.arraycopy(chunk, inChunk, dst, off + total, n);
                total += n;
                position += n;
            }
            return total;
        }

        public int read(byte[] dst) throws IOException {
            return read(dst, 0, dst.length);
        }

        private byte[] chunk(long index) throws IOException {
            if (index == cachedIndex) {
                return cached;
            }
            if (index <= highestIndex) {
                throw new IOException("chunk " + index + " would be encrypted twice");
            }
            long chunks = chunkCount(paddedLength);
            if (index >= chunks) {
                throw new IOException("chunk out of range");
            }
            long start = index * CHUNK;
            int size = (int) Math.min(CHUNK, paddedLength - start);
            byte[] in = new byte[size];
            int real = (int) Math.max(0, Math.min(size, plainLength - start));
            if (real > 0) {
                plain.seek(offset + start);
                plain.readFully(in, 0, real);
            }
            if (plain.length() != fileLength) {
                throw new IOException("file changed while uploading");
            }
            try {
                cached = cipher(Cipher.ENCRYPT_MODE, key, index, index == chunks - 1).doFinal(in);
            } catch (GeneralSecurityException e) {
                throw new IOException(e);
            }
            cachedIndex = index;
            highestIndex = index;
            return cached;
        }

        @Override
        public void close() throws IOException {
            plain.close();
        }
    }

    /** Encrypts a whole stream at once (used for tests). */
    public static void encrypt(InputStream in, long length, OutputStream out, byte[] key) throws IOException {
        long padded = paddedLength(length);
        long chunks = chunkCount(padded);
        byte[] buf = new byte[CHUNK];
        long done = 0;
        try {
            for (long i = 0; i < chunks; i++) {
                int size = (int) Math.min(CHUNK, padded - done);
                int real = (int) Math.max(0, Math.min(size, length - done));
                readFully(in, buf, real);
                for (int k = real; k < size; k++) {
                    buf[k] = 0;
                }
                out.write(cipher(Cipher.ENCRYPT_MODE, key, i, i == chunks - 1).doFinal(buf, 0, size));
                done += size;
            }
        } catch (GeneralSecurityException e) {
            throw new IOException(e);
        }
    }

    // ---- decryption (download) ------------------------------------------------------------------

    /**
     * Decrypts a downloaded file of real size {@code length} into {@code out}. The output is
     * complete and authentic when this returns; on any failure it is deleted and an exception is
     * thrown, so a partial or forged file never ends up where the app would show it.
     */
    public static void decrypt(File in, File out, byte[] key, long length) throws IOException, AuthenticationException {
        decrypt(in, out, key, length, -1);
    }

    /** The same for a file that was deflated before encryption and is {@code unpacked} bytes long (-1: it was not). */
    public static void decrypt(File in, File out, byte[] key, long length, long unpacked) throws IOException, AuthenticationException {
        boolean ok = false;
        try {
            long cipherLen = in.length();
            if (length < 0 || cipherLen != encryptedLength(length)) {
                throw new AuthenticationException("wrong size");
            }
            try (InputStream input = new FileInputStream(in);
                 OutputStream file = new BufferedOutputStream(new FileOutputStream(out), 256 * 1024);
                 OutputStream output = unpacked < 0 ? file : new InflaterOutputStream(new Limited(file, unpacked))) {
                decrypt(input, cipherLen, output, key, length);
            }
            if (out.length() != (unpacked < 0 ? length : unpacked)) {
                throw new IOException("short write");
            }
            ok = true;
        } finally {
            if (!ok) {
                //noinspection ResultOfMethodCallIgnored
                out.delete();
            }
        }
    }

    /**
     * Decrypts a piece of a larger file straight into its place in {@code whole}, which has its full
     * length already. If this throws, the place may hold a part of the piece: it does not count as here.
     */
    static void decryptInto(File in, File whole, long offset, byte[] key, long length) throws IOException, AuthenticationException {
        long cipherLen = in.length();
        if (length < 0 || cipherLen != encryptedLength(length)) {
            throw new AuthenticationException("wrong size");
        }
        if (!whole.isFile()) {
            throw new IOException("no place for the piece"); // deleted meanwhile; opening it would make a new one
        }
        try (InputStream input = new FileInputStream(in); RandomAccessFile file = new RandomAccessFile(whole, "rw")) {
            if (offset < 0 || length > file.length() - offset) {
                throw new IOException("no place for the piece");
            }
            file.seek(offset);
            decrypt(input, cipherLen, new OutputStream() {
                @Override
                public void write(int b) throws IOException {
                    file.write(b);
                }

                @Override
                public void write(byte[] b, int off, int len) throws IOException {
                    file.write(b, off, len);
                }
            }, key, length);
        }
    }

    public static void decrypt(InputStream in, long cipherLength, OutputStream out, byte[] key, long length) throws IOException, AuthenticationException {
        long padded = plainLength(cipherLength);
        if (padded < 0 || length < 0 || padded != paddedLength(length)) {
            throw new AuthenticationException("wrong size");
        }
        long chunks = chunkCount(padded);
        byte[] buf = new byte[CHUNK + TAG];
        long remaining = cipherLength;
        long written = 0;
        for (long i = 0; i < chunks; i++) {
            int size = (int) Math.min(CHUNK + TAG, remaining);
            readFully(in, buf, size);
            remaining -= size;
            byte[] chunk;
            try {
                chunk = cipher(Cipher.DECRYPT_MODE, key, i, i == chunks - 1).doFinal(buf, 0, size);
            } catch (AEADBadTagException e) {
                throw new AuthenticationException("chunk " + i + " does not authenticate");
            } catch (GeneralSecurityException e) {
                throw new IOException(e);
            }
            int real = (int) Math.max(0, Math.min(chunk.length, length - written));
            for (int k = real; k < chunk.length; k++) {
                if (chunk[k] != 0) {
                    throw new AuthenticationException("bad padding");
                }
            }
            out.write(chunk, 0, real);
            written += real;
        }
        if (remaining != 0 || in.read() != -1 || written != length) {
            throw new AuthenticationException("trailing data");
        }
    }

    private static void readFully(InputStream in, byte[] buf, int size) throws IOException {
        int done = 0;
        while (done < size) {
            int n = in.read(buf, done, size - done);
            if (n < 0) {
                throw new EOFException();
            }
            done += n;
        }
    }
}
