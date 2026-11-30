/*
 * Spidergram: end-to-end encryption for chosen Telegram group chats.
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram;

import java.io.ByteArrayOutputStream;

/**
 * Encodes the tiny blurred preview Telegram shows before a photo or video is downloaded, in
 * Telegram's own "stripped" format: a baseline JPEG whose 620-byte header is fixed and left out.
 * The app rebuilds the file as header || scan || FFD9 (ImageLoader.getStrippedPhotoBitmap), so the
 * scan must be coded with exactly the tables of that header, which is why this small encoder
 * exists. Pure Java, tested on a desktop JVM against a stock JPEG decoder.
 *
 * <pre>
 * stripped = 0x01 || height || width || entropy-coded scan
 * </pre>
 * The scan is YCbCr 4:2:0, quantized with the header's tables (about JPEG quality 20) and coded
 * with its standard Huffman tables. The preview travels inside the encrypted caption; the server
 * never sees it.
 */
public final class SpiderThumb {

    /** Longer side of a preview, like the stripped previews Telegram's servers make. */
    public static final int MAX_SIDE = 40;

    /** Bitmaps.header of the app: JFIF, two DQT, SOF0 (patched size), four DHT, SOS. */
    static final String HEADER_HEX =
            "ffd8ffe000104a46494600010100000100010000ffdb004300281c1e231e19282321232d2b28303c64413c37373c7b585d4964918099968f808c8aa0b4e6c3a0aadaad8a8cc8ffcbdaeef5ffffff9bc1fffffffaffe6fdfff8ffdb0043012b2d2d3c353c76414176f8a58ca5f8f8f8f8f8f8f8f8f8f8f8f8f8f8f8f8f8f8f8f8f8f8f8f8f8f8f8f8f8f8f8f8f8f8f8f8f8f8f8f8f8f8f8f8f8f8f8f8f8f8"
            + "ffc0001108001e002803012200021101031101"
            + "ffc4001f0000010501010101010100000000000000000102030405060708090a0b"
            + "ffc400b5100002010303020403050504040000017d01020300041105122131410613516107227114328191a1082342b1c11552d1f02433627282090a161718191a25262728292a3435363738393a434445464748494a535455565758595a636465666768696a737475767778797a838485868788898a92939495969798999aa2a3a4a5a6a7a8a9aab2b3b4b5b6b7b8b9bac2c3c4c5c6c7c8c9cad2d3d4d5d6d7d8d9dae1e2e3e4e5e6e7e8e9eaf1f2f3f4f5f6f7f8f9fa"
            + "ffc4001f0100030101010101010101010000000000000102030405060708090a0b"
            + "ffc400b51100020102040403040705040400010277000102031104052131061241510761711322328108144291a1b1c109233352f0156272d10a162434e125f11718191a262728292a35363738393a434445464748494a535455565758595a636465666768696a737475767778797a82838485868788898a92939495969798999aa2a3a4a5a6a7a8a9aab2b3b4b5b6b7b8b9bac2c3c4c5c6c7c8c9cad2d3d4d5d6d7d8d9dae2e3e4e5e6e7e8e9eaf2f3f4f5f6f7f8f9fa"
            + "ffda000c03010002110311003f00";
    static final int HEIGHT_OFFSET = 164;
    static final int WIDTH_OFFSET = 166;

    private static final int[] ZIGZAG = {
            0, 1, 8, 16, 9, 2, 3, 10, 17, 24, 32, 25, 18, 11, 4, 5,
            12, 19, 26, 33, 40, 48, 41, 34, 27, 20, 13, 6, 7, 14, 21, 28,
            35, 42, 49, 56, 57, 50, 43, 36, 29, 22, 15, 23, 30, 37, 44, 51,
            58, 59, 52, 45, 38, 31, 39, 46, 53, 60, 61, 54, 47, 55, 62, 63};

    /** Quantizers in natural (row-major) order: [0] luma, [1] chroma. */
    private static final int[][] QUANT = new int[2][64];
    /** Huffman code and length per symbol: [0] DC luma, [1] AC luma, [2] DC chroma, [3] AC chroma. */
    private static final int[][] CODE = new int[4][256];
    private static final int[][] LENGTH = new int[4][256];
    private static final double[][] COS = new double[8][8];

    static {
        byte[] h = header();
        int pos = 2;
        while (pos + 4 <= h.length) {
            int marker = h[pos + 1] & 0xff;
            int len = ((h[pos + 2] & 0xff) << 8) | (h[pos + 3] & 0xff);
            int seg = pos + 4;
            if (marker == 0xDB) {
                int id = h[seg] & 0x0f;
                for (int k = 0; k < 64; k++) {
                    QUANT[id][ZIGZAG[k]] = h[seg + 1 + k] & 0xff;
                }
            } else if (marker == 0xC4) {
                int cls = (h[seg] >> 4) & 0x0f;
                int id = h[seg] & 0x0f;
                int table = id * 2 + cls;
                int code = 0;
                int v = seg + 17;
                for (int bits = 1; bits <= 16; bits++) {
                    int count = h[seg + bits] & 0xff;
                    for (int i = 0; i < count; i++) {
                        int symbol = h[v++] & 0xff;
                        CODE[table][symbol] = code++;
                        LENGTH[table][symbol] = bits;
                    }
                    code <<= 1;
                }
            } else if (marker == 0xDA) {
                break;
            }
            pos += 2 + len;
        }
        for (int x = 0; x < 8; x++) {
            for (int u = 0; u < 8; u++) {
                COS[x][u] = Math.cos((2 * x + 1) * u * Math.PI / 16.0);
            }
        }
    }

    private SpiderThumb() {
    }

    static byte[] header() {
        byte[] out = new byte[HEADER_HEX.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(HEADER_HEX.substring(2 * i, 2 * i + 2), 16);
        }
        return out;
    }

    /** Preview size for a picture of w x h: the longer side becomes {@link #MAX_SIDE}. */
    public static int[] previewSize(int w, int h) {
        if (w <= 0 || h <= 0) {
            return new int[]{MAX_SIDE, MAX_SIDE};
        }
        if (w >= h) {
            return new int[]{MAX_SIDE, Math.max(1, Math.round(MAX_SIDE * (float) h / w))};
        }
        return new int[]{Math.max(1, Math.round(MAX_SIDE * (float) w / h)), MAX_SIDE};
    }

    /** Encodes ARGB pixels (row-major, w*h, w and h in 1..255) as Telegram stripped bytes. */
    public static byte[] encode(int[] argb, int w, int h) {
        if (w < 1 || h < 1 || w > 255 || h > 255 || argb.length < w * h) {
            throw new IllegalArgumentException("bad size");
        }
        int pw = (w + 15) & ~15;
        int ph = (h + 15) & ~15;
        double[] y = new double[pw * ph];
        double[] cb = new double[pw * ph];
        double[] cr = new double[pw * ph];
        for (int row = 0; row < ph; row++) {
            int sy = Math.min(row, h - 1);
            for (int col = 0; col < pw; col++) {
                int sx = Math.min(col, w - 1);
                int p = argb[sy * w + sx];
                int r = (p >> 16) & 0xff;
                int g = (p >> 8) & 0xff;
                int b = p & 0xff;
                int alpha = (p >>> 24) & 0xff;
                if (alpha != 255) {
                    // Transparent parts (stickers) over white, as a chat bubble would show them.
                    r = (r * alpha + 255 * (255 - alpha)) / 255;
                    g = (g * alpha + 255 * (255 - alpha)) / 255;
                    b = (b * alpha + 255 * (255 - alpha)) / 255;
                }
                int i = row * pw + col;
                y[i] = 0.299 * r + 0.587 * g + 0.114 * b;
                cb[i] = -0.168736 * r - 0.331264 * g + 0.5 * b + 128;
                cr[i] = 0.5 * r - 0.418688 * g - 0.081312 * b + 128;
            }
        }

        BitWriter out = new BitWriter();
        int[] lastDc = new int[3];
        double[] block = new double[64];
        for (int my = 0; my < ph; my += 16) {
            for (int mx = 0; mx < pw; mx += 16) {
                for (int by = 0; by < 2; by++) {
                    for (int bx = 0; bx < 2; bx++) {
                        for (int j = 0; j < 8; j++) {
                            for (int i = 0; i < 8; i++) {
                                block[j * 8 + i] = y[(my + by * 8 + j) * pw + mx + bx * 8 + i];
                            }
                        }
                        lastDc[0] = codeBlock(out, block, 0, lastDc[0]);
                    }
                }
                for (int c = 1; c <= 2; c++) {
                    double[] plane = c == 1 ? cb : cr;
                    for (int j = 0; j < 8; j++) {
                        for (int i = 0; i < 8; i++) {
                            int x0 = mx + i * 2;
                            int y0 = my + j * 2;
                            block[j * 8 + i] = (plane[y0 * pw + x0] + plane[y0 * pw + x0 + 1]
                                    + plane[(y0 + 1) * pw + x0] + plane[(y0 + 1) * pw + x0 + 1]) / 4;
                        }
                    }
                    lastDc[c] = codeBlock(out, block, 1, lastDc[c]);
                }
            }
        }
        out.flush();

        byte[] scan = out.toByteArray();
        byte[] result = new byte[3 + scan.length];
        result[0] = 1;
        result[1] = (byte) h;
        result[2] = (byte) w;
        System.arraycopy(scan, 0, result, 3, scan.length);
        return result;
    }

    /** The full JPEG file that the app builds from stripped bytes (for tests). */
    static byte[] toJpeg(byte[] stripped) {
        byte[] header = header();
        byte[] out = new byte[header.length + stripped.length - 3 + 2];
        System.arraycopy(header, 0, out, 0, header.length);
        System.arraycopy(stripped, 3, out, header.length, stripped.length - 3);
        out[out.length - 2] = (byte) 0xFF;
        out[out.length - 1] = (byte) 0xD9;
        out[HEIGHT_OFFSET] = stripped[1];
        out[WIDTH_OFFSET] = stripped[2];
        return out;
    }

    /** DCT, quantization and Huffman coding of one 8x8 block. Returns its DC value. */
    private static int codeBlock(BitWriter out, double[] pixels, int component, int lastDc) {
        int[] quant = QUANT[component];
        int[] q = new int[64];
        for (int v = 0; v < 8; v++) {
            for (int u = 0; u < 8; u++) {
                double sum = 0;
                for (int yy = 0; yy < 8; yy++) {
                    for (int xx = 0; xx < 8; xx++) {
                        sum += (pixels[yy * 8 + xx] - 128) * COS[xx][u] * COS[yy][v];
                    }
                }
                double cu = u == 0 ? Math.sqrt(0.5) : 1;
                double cv = v == 0 ? Math.sqrt(0.5) : 1;
                double coefficient = 0.25 * cu * cv * sum;
                q[v * 8 + u] = (int) Math.round(coefficient / quant[v * 8 + u]);
            }
        }
        int dcTable = component * 2;
        int acTable = component * 2 + 1;

        int diff = q[0] - lastDc;
        int category = category(diff);
        out.write(CODE[dcTable][category], LENGTH[dcTable][category]);
        if (category > 0) {
            out.write(extraBits(diff, category), category);
        }

        int run = 0;
        for (int k = 1; k < 64; k++) {
            int value = q[ZIGZAG[k]];
            if (value == 0) {
                run++;
                continue;
            }
            while (run > 15) {
                out.write(CODE[acTable][0xF0], LENGTH[acTable][0xF0]);
                run -= 16;
            }
            int size = category(value);
            int symbol = (run << 4) | size;
            out.write(CODE[acTable][symbol], LENGTH[acTable][symbol]);
            out.write(extraBits(value, size), size);
            run = 0;
        }
        if (run > 0) {
            out.write(CODE[acTable][0x00], LENGTH[acTable][0x00]);
        }
        return q[0];
    }

    private static int category(int value) {
        int a = Math.abs(value);
        int bits = 0;
        while (a > 0) {
            bits++;
            a >>= 1;
        }
        return bits;
    }

    private static int extraBits(int value, int size) {
        return value >= 0 ? value : value + (1 << size) - 1;
    }

    private static final class BitWriter {
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream(512);
        private int acc;
        private int count;

        void write(int bits, int length) {
            if (length == 0) {
                return;
            }
            if (length > 16 || length < 0) {
                throw new IllegalStateException("bad code length");
            }
            for (int i = length - 1; i >= 0; i--) {
                acc = (acc << 1) | ((bits >> i) & 1);
                count++;
                if (count == 8) {
                    put(acc);
                    acc = 0;
                    count = 0;
                }
            }
        }

        private void put(int b) {
            bytes.write(b);
            if (b == 0xFF) {
                bytes.write(0);
            }
        }

        void flush() {
            if (count > 0) {
                put(((acc << (8 - count)) | ((1 << (8 - count)) - 1)) & 0xFF);
                acc = 0;
                count = 0;
            }
        }

        byte[] toByteArray() {
            return bytes.toByteArray();
        }
    }
}
