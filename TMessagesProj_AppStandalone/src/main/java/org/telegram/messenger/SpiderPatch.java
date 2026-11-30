/*
 * Spidergram: applies update patches made by .github/scripts/spider_patch.py.
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;

/**
 * bspatch for zlib-packed patches: rebuilds the new APK from the installed one. Pure Java, so it
 * is tested on a desktop against real releases. Streams everything (a few hundred KB of memory)
 * and refuses to produce anything whose SHA-256 differs from the one in the patch header.
 */
public final class SpiderPatch {

    private static final byte[] MAGIC = {'S', 'P', 'D', 'P', 'T', '0', '0', '1'};
    private static final int HEADER_BYTES = 8 + 16 + 64 + 32;
    private static final long MAX_SIZE = 512L * 1024 * 1024;
    private static final long MAX_CONTROL = 10_000_000L;

    private SpiderPatch() {
    }

    public static final class PatchException extends IOException {
        PatchException(String message) {
            super(message);
        }
    }

    /** Applies the patch; throws if anything does not match, leaving no usable output. */
    public static void apply(File oldFile, File patchFile, File outFile) throws IOException {
        if (outFile.exists() && !outFile.delete()) {
            throw new IOException("cannot replace " + outFile);
        }
        byte[] newSha = new byte[32];
        long newSize;
        long count;
        long lc;
        long ld;
        try (DataInputStream h = new DataInputStream(new BufferedInputStream(new FileInputStream(patchFile)))) {
            byte[] magic = new byte[8];
            h.readFully(magic);
            if (!Arrays.equals(magic, MAGIC)) {
                throw new PatchException("not a Spidergram patch");
            }
            long oldSize = h.readLong();
            newSize = h.readLong();
            h.readFully(new byte[32]); // old SHA-256: checked by the caller before downloading
            h.readFully(newSha);
            count = h.readLong();
            lc = h.readLong();
            ld = h.readLong();
            h.readLong(); // extra block: runs to the end of the file
            if (oldSize != oldFile.length() || newSize < 0 || newSize > MAX_SIZE || count < 0 || count > MAX_CONTROL
                    || lc < 0 || ld < 0 || HEADER_BYTES + lc + ld > patchFile.length()) {
                throw new PatchException("patch does not fit this file");
            }
        }
        long oldSize = oldFile.length();
        byte[] a = new byte[64 * 1024];
        byte[] b = new byte[64 * 1024];
        MessageDigest sha;
        try {
            sha = MessageDigest.getInstance("SHA-256");
        } catch (Exception e) {
            throw new IOException(e);
        }
        try (RandomAccessFile old = new RandomAccessFile(oldFile, "r");
             DataInputStream ctrl = new DataInputStream(section(patchFile, HEADER_BYTES));
             InputStream diff = section(patchFile, HEADER_BYTES + lc);
             InputStream extra = section(patchFile, HEADER_BYTES + lc + ld);
             OutputStream out = new BufferedOutputStream(new FileOutputStream(outFile), 64 * 1024)) {
            long oldPos = 0;
            long newPos = 0;
            for (long i = 0; i < count; i++) {
                long x = ctrl.readLong();
                long y = ctrl.readLong();
                long z = ctrl.readLong();
                if (x < 0 || y < 0 || x > newSize - newPos || y > newSize - newPos - x) {
                    throw new PatchException("corrupt control block");
                }
                // x bytes: diff + old
                for (long left = x; left > 0; ) {
                    int n = (int) Math.min(left, a.length);
                    readFully(diff, a, n);
                    Arrays.fill(b, 0, n, (byte) 0);
                    long lo = Math.max(oldPos, 0);
                    long hi = Math.min(oldPos + n, oldSize);
                    if (lo < hi) {
                        old.seek(lo);
                        old.readFully(b, (int) (lo - oldPos), (int) (hi - lo));
                    }
                    for (int k = 0; k < n; k++) {
                        a[k] += b[k];
                    }
                    out.write(a, 0, n);
                    sha.update(a, 0, n);
                    oldPos += n;
                    newPos += n;
                    left -= n;
                }
                // y bytes: copied from extra
                for (long left = y; left > 0; ) {
                    int n = (int) Math.min(left, a.length);
                    readFully(extra, a, n);
                    out.write(a, 0, n);
                    sha.update(a, 0, n);
                    newPos += n;
                    left -= n;
                }
                oldPos += z;
            }
            if (newPos != newSize) {
                throw new PatchException("patch ended early");
            }
        } catch (IOException e) {
            outFile.delete();
            throw e;
        }
        if (!MessageDigest.isEqual(sha.digest(), newSha)) {
            outFile.delete();
            throw new PatchException("result does not match");
        }
    }

    /** SHA-256 of a whole file, lower-case hex. */
    public static String sha256(File file) throws IOException {
        try (InputStream in = new FileInputStream(file)) {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) != -1) {
                md.update(buf, 0, n);
            }
            StringBuilder sb = new StringBuilder(64);
            for (byte x : md.digest()) {
                sb.append(Character.forDigit((x >> 4) & 0xf, 16)).append(Character.forDigit(x & 0xf, 16));
            }
            return sb.toString();
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException(e);
        }
    }

    private static InputStream section(File file, long offset) throws IOException {
        FileInputStream in = new FileInputStream(file);
        try {
            long skipped = 0;
            while (skipped < offset) {
                long s = in.skip(offset - skipped);
                if (s <= 0) {
                    throw new EOFException();
                }
                skipped += s;
            }
        } catch (IOException e) {
            in.close();
            throw e;
        }
        return new InflaterInputStream(new BufferedInputStream(in, 64 * 1024), new Inflater(), 64 * 1024);
    }

    private static void readFully(InputStream in, byte[] buf, int n) throws IOException {
        int off = 0;
        while (off < n) {
            int r = in.read(buf, off, n - off);
            if (r < 0) {
                throw new PatchException("patch data ended early");
            }
            off += r;
        }
    }
}
