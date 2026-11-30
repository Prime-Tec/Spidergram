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
 * ciphertext = chunk_0 || chunk_1 || ... || chunk_n
 * chunk_i    = AES-256-GCM(file key, nonce_i, plaintext[i*64 KiB .. +64 KiB], aad) incl. 16-byte tag
 * nonce_i    = last(1) || 0x000000 || be64(i)      last = 1 only for the final chunk
 * aad        = "spidergram/file/1"
 * </pre>
 *
 * This is the STREAM construction (Hoang, Reyhanitabar, Rogaway, Vizar 2015): every chunk is
 * authenticated on its own, so the file can be decrypted in one pass with constant memory, and
 * because the position and the "final chunk" flag are part of the nonce, the server cannot
 * reorder, drop, duplicate or cut off chunks without the decryption failing. An empty file is one
 * empty final chunk. A key is used for one file only, so the counter nonces never repeat; the
 * encryptor additionally refuses to encrypt a chunk twice.
 */
public final class SpiderFile {

    public static final int KEY_BYTES = 32;
    public static final int CHUNK = 64 * 1024;
    public static final int TAG = 16;
    private static final int NONCE = 12;
    private static final byte[] AAD = "spidergram/file/1".getBytes(StandardCharsets.US_ASCII);

    private SpiderFile() {
    }

    public static final class AuthenticationException extends Exception {
        public AuthenticationException(String message) {
            super(message);
        }
    }

    // ---- sizes ----------------------------------------------------------------------------------

    static long chunkCount(long plainLength) {
        return plainLength == 0 ? 1 : (plainLength + CHUNK - 1) / CHUNK;
    }

    public static long cipherLength(long plainLength) {
        if (plainLength < 0) {
            throw new IllegalArgumentException("negative length");
        }
        return plainLength + chunkCount(plainLength) * TAG;
    }

    /** Plaintext length of a well-formed ciphertext of this length, or -1 if no plaintext has it. */
    public static long plainLength(long cipherLength) {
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
        private final long plainLength;
        private final long cipherLength;
        private long position;
        private long cachedIndex = -1;
        private byte[] cached;
        private long highestIndex = -1;

        public Encryptor(File file, byte[] key) throws IOException {
            if (key == null || key.length != KEY_BYTES) {
                throw new IllegalArgumentException("bad key");
            }
            this.plain = new RandomAccessFile(file, "r");
            this.key = key.clone();
            this.plainLength = plain.length();
            this.cipherLength = SpiderFile.cipherLength(plainLength);
        }

        public long plainLength() {
            return plainLength;
        }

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
            long chunks = chunkCount(plainLength);
            if (index >= chunks) {
                throw new IOException("chunk out of range");
            }
            long start = index * CHUNK;
            int size = (int) Math.min(CHUNK, plainLength - start);
            byte[] in = new byte[size];
            plain.seek(start);
            plain.readFully(in);
            if (plain.length() != plainLength) {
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

    /** Encrypts a whole stream at once (used for small in-memory data and tests). */
    public static void encrypt(InputStream in, long plainLength, OutputStream out, byte[] key) throws IOException {
        long chunks = chunkCount(plainLength);
        byte[] buf = new byte[CHUNK];
        long done = 0;
        try {
            for (long i = 0; i < chunks; i++) {
                int size = (int) Math.min(CHUNK, plainLength - done);
                readFully(in, buf, size);
                out.write(cipher(Cipher.ENCRYPT_MODE, key, i, i == chunks - 1).doFinal(buf, 0, size));
                done += size;
            }
        } catch (GeneralSecurityException e) {
            throw new IOException(e);
        }
    }

    // ---- decryption (download) ------------------------------------------------------------------

    /**
     * Decrypts a downloaded file into {@code out}. The output is complete and authentic when this
     * returns; on any failure it is deleted and an exception is thrown, so a partial or forged file
     * never ends up where the app would show it.
     */
    public static void decrypt(File in, File out, byte[] key, long expectedPlainLength) throws IOException, AuthenticationException {
        boolean ok = false;
        try {
            long cipherLen = in.length();
            long plainLen = plainLength(cipherLen);
            if (plainLen < 0 || expectedPlainLength >= 0 && plainLen != expectedPlainLength) {
                throw new AuthenticationException("wrong size");
            }
            try (InputStream input = new FileInputStream(in);
                 OutputStream output = new BufferedOutputStream(new FileOutputStream(out), 256 * 1024)) {
                decrypt(input, cipherLen, output, key);
            }
            if (out.length() != plainLen) {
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

    public static void decrypt(InputStream in, long cipherLength, OutputStream out, byte[] key) throws IOException, AuthenticationException {
        long plainLen = plainLength(cipherLength);
        if (plainLen < 0) {
            throw new AuthenticationException("wrong size");
        }
        long chunks = chunkCount(plainLen);
        byte[] buf = new byte[CHUNK + TAG];
        long remaining = cipherLength;
        for (long i = 0; i < chunks; i++) {
            int size = (int) Math.min(CHUNK + TAG, remaining);
            readFully(in, buf, size);
            remaining -= size;
            try {
                out.write(cipher(Cipher.DECRYPT_MODE, key, i, i == chunks - 1).doFinal(buf, 0, size));
            } catch (AEADBadTagException e) {
                throw new AuthenticationException("chunk " + i + " does not authenticate");
            } catch (GeneralSecurityException e) {
                throw new IOException(e);
            }
        }
        if (remaining != 0 || in.read() != -1) {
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
