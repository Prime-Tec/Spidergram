/*
 * Spidergram: end-to-end encryption for chosen Telegram group chats.
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram;

import java.io.ByteArrayOutputStream;
import java.lang.ref.SoftReference;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * Compression of message texts before they are encrypted. Pure Java, testable on a desktop JVM.
 *
 * A chat message is a few dozen bytes long: too little for deflate to learn anything from. This is a
 * small context-mixing compressor (the family of PAQ/lpaq: several predictions of the next bit, made
 * from the last 1, 2, 3, 4, 6, 8 bytes, the current word and the word before it, are mixed by a tiny
 * online-trained network and drive an arithmetic coder) that has read a built-in sample of ordinary
 * chat Russian and English ({@link SpiderPackDict}) before the first byte of every message.
 *
 * <pre>
 * packed = version(1)=1 || length of the body (varint) || arithmetic code
 * </pre>
 *
 * The code may be followed by any number of zero bytes (the padding of the envelope): the decoder
 * knows how many bytes to produce and reads zeros past the end anyway.
 *
 * Every message starts from the same state, so messages say nothing about each other, and only
 * integer arithmetic is used, so every device computes the same. The sample and the arithmetic are
 * part of the format: they must never change under this version number.
 *
 * Compressing before encrypting lets the length of a ciphertext depend on the text, not only on its
 * length. That would matter if somebody could mix text of their own into a message next to a secret
 * and watch the lengths over many tries (CRIME, BREACH). A chat message is written once, by one
 * person, and is compressed alone; what remains is hidden by the padding in SpiderCodec.
 */
final class SpiderPack {

    private static final byte VERSION = 1;
    /** Longer bodies go to deflate, which is fast. Telegram's longest message is far below this. */
    static final int MAX_BODY = 48 * 1024;

    private SpiderPack() {
    }

    /** Null if the body is empty or too long (the caller then uses something else). */
    static byte[] pack(byte[] body) {
        if (body == null || body.length == 0 || body.length > MAX_BODY) {
            return null;
        }
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream(body.length / 2 + 16);
            out.write(VERSION);
            int n = body.length;
            while (n >= 0x80) {
                out.write(n & 0x7f | 0x80);
                n >>>= 7;
            }
            out.write(n);
            synchronized (lock) {
                Model m = model();
                m.begin();
                try {
                    Encoder e = new Encoder(m, out);
                    for (byte b : body) {
                        e.encode(b & 0xff);
                    }
                    e.finish();
                } finally {
                    m.end();
                }
            }
            byte[] packed = out.toByteArray();
            // Zeros at the end are implied.
            int end = packed.length;
            while (end > 2 && packed[end - 1] == 0) {
                end--;
            }
            packed = Arrays.copyOf(packed, end);
            // A wrong bit would cost the whole message: look before it is sent.
            return Arrays.equals(unpack(packed, MAX_BODY), body) ? packed : null;
        } catch (Throwable e) {
            return null;
        }
    }

    /** Null if the data is malformed or longer than max when unpacked. */
    static byte[] unpack(byte[] packed, int max) {
        if (packed == null || packed.length < 2 || packed[0] != VERSION) {
            return null;
        }
        int at = 1;
        int length = 0;
        int shift = 0;
        while (true) {
            if (at >= packed.length || shift > 21) {
                return null;
            }
            int b = packed[at++];
            length |= (b & 0x7f) << shift;
            shift += 7;
            if (b >= 0) {
                break;
            }
        }
        if (length <= 0 || length > Math.min(max, MAX_BODY)) {
            return null;
        }
        byte[] out = new byte[length];
        synchronized (lock) {
            Model m = model();
            m.begin();
            try {
                Decoder d = new Decoder(m, packed, at);
                for (int i = 0; i < length; i++) {
                    out[i] = (byte) d.decode();
                }
            } finally {
                m.end();
            }
        }
        return out;
    }

    // ---- the model that has read the sample ---------------------------------------------------------

    /** Reads the sample ahead of time: the first message then does not wait for it. */
    static void warmUp() {
        Thread t = new Thread(() -> {
            try {
                synchronized (lock) {
                    model();
                }
            } catch (Throwable ignore) {
            }
        }, "spiderPack");
        t.setPriority(Thread.MIN_PRIORITY);
        t.start();
    }

    private static final Object lock = new Object();
    /** About 6 MB; given back when the phone runs out of memory and built again (some 30 ms) when needed. */
    private static SoftReference<Model> cached;

    private static Model model() {
        Model m = cached == null ? null : cached.get();
        if (m == null) {
            m = new Model();
            byte[] sample = SpiderPackDict.sample();
            for (byte b : sample) {
                int c = b & 0xff;
                for (int i = 7; i >= 0; i--) {
                    m.predict();
                    m.update(c >>> i & 1);
                }
            }
            cached = new SoftReference<>(m);
        }
        return m;
    }

    // ---- arithmetic coder (32 bits, carryless, 16-bit probabilities) ----------------------------------

    private static int split(int x1, int x2, int p) {
        long range = (x2 & 0xffffffffL) - (x1 & 0xffffffffL);
        return (int) ((x1 & 0xffffffffL) + (range >>> 16) * p + ((range & 0xffff) * p >>> 16));
    }

    private static final class Encoder {
        private final Model m;
        private final ByteArrayOutputStream out;
        private int x1;
        private int x2 = -1;

        Encoder(Model m, ByteArrayOutputStream out) {
            this.m = m;
            this.out = out;
        }

        void encode(int c) {
            for (int i = 7; i >= 0; i--) {
                int bit = c >>> i & 1;
                int mid = split(x1, x2, m.predict());
                if (bit == 1) {
                    x2 = mid;
                } else {
                    x1 = mid + 1;
                }
                m.update(bit);
                while (((x1 ^ x2) & 0xff000000) == 0) {
                    out.write(x2 >>> 24);
                    x1 <<= 8;
                    x2 = x2 << 8 | 255;
                }
            }
        }

        /** The shortest byte string that stays inside the last interval when zeros follow. */
        void finish() {
            long lo = x1 & 0xffffffffL;
            long hi = x2 & 0xffffffffL;
            for (int bytes = 0; bytes <= 4; bytes++) {
                long step = 1L << 8 * (4 - bytes);
                long v = (lo + step - 1) / step * step;
                if (v <= hi) {
                    for (int i = 0; i < bytes; i++) {
                        out.write((int) (v >>> 24 - 8 * i) & 0xff);
                    }
                    return;
                }
            }
        }
    }

    private static final class Decoder {
        private final Model m;
        private final byte[] in;
        private int at;
        private int x1;
        private int x2 = -1;
        private int x;

        Decoder(Model m, byte[] in, int at) {
            this.m = m;
            this.in = in;
            this.at = at;
            for (int i = 0; i < 4; i++) {
                x = x << 8 | next();
            }
        }

        private int next() {
            return at < in.length ? in[at++] & 0xff : 0;
        }

        int decode() {
            int c = 0;
            for (int i = 0; i < 8; i++) {
                int mid = split(x1, x2, m.predict());
                int bit = (x & 0xffffffffL) <= (mid & 0xffffffffL) ? 1 : 0;
                if (bit == 1) {
                    x2 = mid;
                } else {
                    x1 = mid + 1;
                }
                m.update(bit);
                c = c << 1 | bit;
                while (((x1 ^ x2) & 0xff000000) == 0) {
                    x1 <<= 8;
                    x2 = x2 << 8 | 255;
                    x = x << 8 | next();
                }
            }
            return c;
        }
    }

    // ---- prediction ---------------------------------------------------------------------------------

    /** ln(x / (1 - x)) and back, as integers: 4096 = 1.0, stretched values are in 1/256. */
    private static final int[] STRETCH = new int[4096];

    private static int squash(int d) {
        if (d > 2047) {
            return 4095;
        }
        if (d < -2047) {
            return 1;
        }
        int w = d & 127;
        int i = (d >> 7) + 16;
        return SQUASH[i] * (128 - w) + SQUASH[i + 1] * w + 64 >> 7;
    }

    private static final int[] SQUASH = {
            1, 2, 3, 6, 10, 16, 27, 45, 73, 120, 194, 310, 488, 747, 1101, 1546, 2047, 2549, 2994, 3348, 3607, 3785,
            3901, 3975, 4022, 4050, 4068, 4079, 4085, 4089, 4092, 4093, 4094};

    /** How far a counter moves towards the bit it has seen, by the number of bits it has seen (1 / 65536). */
    private static final int[] RATE = new int[16];
    private static final int MAX_COUNT = 15;

    static {
        int pi = 0;
        for (int x = -2047; x <= 2047; x++) {
            int v = squash(x);
            for (int i = pi; i <= v; i++) {
                STRETCH[i] = x;
            }
            pi = v + 1;
        }
        for (int i = pi; i < 4096; i++) {
            STRETCH[i] = 2047;
        }
        for (int i = 0; i < RATE.length; i++) {
            RATE[i] = 65536 * 10 / (10 * i + 12);
        }
    }

    private static final class Model {
        private static final int ORDERS = 9;
        private static final int INPUTS = ORDERS * 2 + 2;
        private static final int[] BITS = {16, 17, 18, 18, 18, 18, 18, 18, 18};
        private static final int HISTORY = 1 << 17;
        private static final int MATCH_BITS = 15;
        private static final int MIN_MATCH = 7;

        private final short[][] prob = new short[ORDERS][];
        /** Low 4 bits: how many bits the counter has seen; high 4 bits: part of the context's hash. */
        private final byte[][] seen = new byte[ORDERS][];
        private final int[] hash = new int[ORDERS];
        private final int[] slot = new int[ORDERS];
        private final byte[] check = new byte[ORDERS];
        private final int[] input = new int[INPUTS];
        private final int[] weights;
        private int weightSet;
        private int weightSet2;
        private int c0 = 1;
        private int c4;
        private int c8;
        private int word;
        private int lastWord;
        private int mixed;
        private int mixed1;
        private int mixed2;

        private final byte[] history = new byte[HISTORY];
        private int pos;
        private final int[] matchAt = new int[1 << MATCH_BITS];
        private int matchPtr;
        private int matchLen;
        private int matchBit;
        private final short[] matchProb = new short[64];

        private static final int SETS = ORDERS + 1;

        Model() {
            for (int i = 0; i < ORDERS; i++) {
                prob[i] = new short[1 << BITS[i]];
                Arrays.fill(prob[i], (short) 0x8000);
                seen[i] = new byte[1 << BITS[i]];
            }
            weights = new int[(SETS + 256) * INPUTS];
            Arrays.fill(weights, (1 << 16) / 9);
            for (int i = 0; i < matchProb.length; i++) {
                matchProb[i] = (short) (65535 - 65535 / (i + 2));
            }
            contexts();
        }

        // ---- every message starts from the same state ---------------------------------------------

        private int[] undoSlot = new int[4096];
        private int[] undoValue = new int[4096];
        private int undo = -1;
        private int[] saved;
        private int[] savedWeights;
        private short[] savedMatch;
        private int[] undoMatch = new int[1024];
        private int undoMatches;

        void begin() {
            undo = 0;
            undoMatches = 0;
            saved = new int[]{c0, c4, c8, word, lastWord, pos, matchPtr, matchLen};
            savedWeights = weights.clone();
            savedMatch = matchProb.clone();
        }

        void end() {
            for (int i = undo - 1; i >= 0; i--) {
                int where = undoSlot[i];
                int order = where >>> 24;
                int index = where & 0xffffff;
                prob[order][index] = (short) (undoValue[i] >>> 8);
                seen[order][index] = (byte) undoValue[i];
            }
            for (int i = undoMatches - 2; i >= 0; i -= 2) {
                matchAt[undoMatch[i]] = undoMatch[i + 1];
            }
            undo = -1;
            c0 = saved[0];
            c4 = saved[1];
            c8 = saved[2];
            word = saved[3];
            lastWord = saved[4];
            pos = saved[5];
            matchPtr = saved[6];
            matchLen = saved[7];
            System.arraycopy(savedWeights, 0, weights, 0, weights.length);
            System.arraycopy(savedMatch, 0, matchProb, 0, matchProb.length);
            contexts();
        }

        private void remember(int order, int index) {
            if (undo < 0) {
                return; // reading the sample
            }
            if (undo == undoSlot.length) {
                undoSlot = Arrays.copyOf(undoSlot, undo * 2);
                undoValue = Arrays.copyOf(undoValue, undo * 2);
            }
            undoSlot[undo] = order << 24 | index;
            undoValue[undo++] = (prob[order][index] & 0xffff) << 8 | seen[order][index] & 0xff;
        }

        // ---- one bit --------------------------------------------------------------------------------

        private static int mix(int a, int b) {
            int h = a * 0x2c1b3c6d + b * 0x297a2d39 + 0x5bd1e995;
            h ^= h >>> 15;
            return h * 0x85ebca6b;
        }

        /** The hashes of the contexts of the next byte. */
        private void contexts() {
            hash[0] = mix(1, c4 & 0xff);
            hash[1] = mix(2, c4 & 0xffff);
            hash[2] = mix(3, c4 & 0xffffff);
            hash[3] = mix(4, c4);
            hash[4] = mix(mix(6, c4), c8 & 0xffff);
            hash[5] = mix(mix(8, c4), c8);
            hash[6] = mix(9, word);
            hash[7] = mix(mix(10, word), lastWord);
            hash[8] = mix(11, 0);
        }

        /** The probability (1..65535 of 65536) that the next bit is 1. */
        int predict() {
            int known = 0;
            for (int i = 0; i < ORDERS; i++) {
                int h = mix(hash[i], c0);
                int index = h >>> 32 - BITS[i];
                byte mark = (byte) (h << 4 & 0xf0);
                slot[i] = index;
                check[i] = mark;
                int s = seen[i][index];
                if ((s & 0xf0) != (mark & 0xf0) || (s & 15) == 0) {
                    input[2 * i] = 0;
                    input[2 * i + 1] = 0;
                } else {
                    int p = prob[i][index] & 0xffff;
                    int n = s & 15;
                    int st = STRETCH[p >>> 4];
                    input[2 * i] = st;
                    // How sure this context is: far from the middle and seen often.
                    input[2 * i + 1] = (p - 32768) * n >> 10;
                    if (i < 8) {
                        known++;
                    }
                }
            }
            int mi = ORDERS * 2;
            if (matchLen > 0) {
                matchBit = history[matchPtr] >>> 7 - bitsDone() & 1;
                if ((history[matchPtr] & 0xff | 256) >>> 8 - bitsDone() != c0) {
                    matchLen = 0;
                }
            }
            if (matchLen > 0) {
                int st = STRETCH[(matchProb[Math.min(matchLen, 63)] & 0xffff) >>> 4];
                input[mi] = matchBit == 1 ? st : -st;
            } else {
                input[mi] = 0;
            }
            input[mi + 1] = 256;

            weightSet = known * INPUTS;
            weightSet2 = (SETS + c0) * INPUTS;
            long a = 0;
            long b = 0;
            for (int i = 0; i < INPUTS; i++) {
                a += (long) input[i] * weights[weightSet + i];
                b += (long) input[i] * weights[weightSet2 + i];
            }
            mixed1 = clamp((int) (a >> 16));
            mixed2 = clamp((int) (b >> 16));
            mixed = clamp(mixed1 + mixed2 >> 1);
            int p = squash16(mixed);
            return p < 24 ? 24 : p > 65535 - 24 ? 65535 - 24 : p;
        }

        private int bitsDone() {
            return 31 - Integer.numberOfLeadingZeros(c0);
        }

        private static int clamp(int d) {
            return d > 2047 ? 2047 : d < -2047 ? -2047 : d;
        }

        /** {@link #squash} with 16 bits of result. */
        private static int squash16(int d) {
            int w = d & 127;
            int i = (d >> 7) + 16;
            return (SQUASH[i] * (128 - w) + (i + 1 < SQUASH.length ? SQUASH[i + 1] : 4095) * w) >> 3;
        }

        void update(int bit) {
            int error1 = ((bit << 12) - squash(mixed1)) * 10;
            int error2 = ((bit << 12) - squash(mixed2)) * 12;
            for (int i = 0; i < INPUTS; i++) {
                weights[weightSet + i] += input[i] * error1 + 0x8000 >> 16;
                weights[weightSet2 + i] += input[i] * error2 + 0x8000 >> 16;
            }
            int target = bit == 1 ? 65535 : 0;
            for (int i = 0; i < ORDERS; i++) {
                int index = slot[i];
                remember(i, index);
                int s = seen[i][index];
                int n;
                int p;
                if ((s & 0xf0) != (check[i] & 0xf0) || (s & 15) == 0) {
                    n = 0;
                    p = 32768;
                } else {
                    n = s & 15;
                    p = prob[i][index] & 0xffff;
                }
                p += (int) ((long) (target - p) * RATE[n] >> 16);
                prob[i][index] = (short) p;
                int limit = i < 2 ? MAX_COUNT : MAX_COUNT - 3;
                seen[i][index] = (byte) (check[i] & 0xf0 | (n < limit ? n + 1 : n));
            }
            if (matchLen > 0) {
                int k = Math.min(matchLen, 63);
                int p = matchProb[k] & 0xffff;
                p += (matchBit == bit ? 65535 - p : -p) >> 6;
                matchProb[k] = (short) p;
                if (matchBit != bit) {
                    matchLen = 0;
                }
            }
            c0 = c0 << 1 | bit;
            if (c0 >= 256) {
                byteDone(c0 & 0xff);
                c0 = 1;
            }
        }

        private void byteDone(int c) {
            history[pos & HISTORY - 1] = (byte) c;
            pos++;
            c8 = c8 << 8 | c4 >>> 24;
            c4 = c4 << 8 | c;
            // Letters of any alphabet continue a word (bytes of UTF-8 above 127 included).
            if (c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= 128) {
                word = mix(word, c >= 'A' && c <= 'Z' ? c + 32 : c) | 1;
            } else if (word != 0) {
                lastWord = word;
                word = 0;
            }
            if (matchLen > 0) {
                matchLen++;
                matchPtr = matchPtr + 1 & HISTORY - 1;
            }
            if (pos >= MIN_MATCH) {
                int h = mix(c4, c8 & 0xff) >>> 32 - MATCH_BITS;
                if (matchLen == 0) {
                    int candidate = matchAt[h];
                    if (candidate > 0) {
                        int len = 0;
                        while (len < 62 && candidate - 1 - len >= 0 && history[candidate - 1 - len & HISTORY - 1] == history[pos - 1 - len & HISTORY - 1]) {
                            len++;
                        }
                        if (len >= MIN_MATCH) {
                            matchLen = len;
                            matchPtr = candidate & HISTORY - 1;
                        }
                    }
                }
                if (undo >= 0) {
                    if (undoMatches + 2 > undoMatch.length) {
                        undoMatch = Arrays.copyOf(undoMatch, undoMatch.length * 2);
                    }
                    undoMatch[undoMatches++] = h;
                    undoMatch[undoMatches++] = matchAt[h];
                }
                matchAt[h] = pos;
            }
            contexts();
        }
    }

    /** For tests. */
    static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }
}
