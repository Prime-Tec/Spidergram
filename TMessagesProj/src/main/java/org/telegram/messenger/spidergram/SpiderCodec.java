/*
 * Spidergram: end-to-end encryption for chosen Telegram group chats.
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

/**
 * Wire format of an encrypted message. Pure Java, no Android or Telegram classes, so it can be
 * tested on a desktop JVM.
 *
 * <pre>
 * wire      = MARKER || cjk14(bytes || 0x80 || 0x00*)       ISO/IEC 7816-4 padding, then 14 bits per char
 * bytes     = header || AES-256-GCM-SIV(aeadKey, nonce, plaintext, aad)
 * header    = version(1) || keyId(4) || nonce(12)
 * aad       = "spidergram/1" || header || context(1) || chatId(8) || senderId(8)
 * plaintext = flags(1) || body                               flags bit 0: body is raw-deflated,
 *                                                             bit 1: body describes an attachment
 * </pre>
 *
 * cjk14 maps every 14 bits to one character U+4E00..U+8DFF (CJK Unified Ideographs). These are
 * single UTF-16 units that no Unicode normalization touches, so a 4096-unit Telegram message
 * carries about 7 KB, more than twice what base64 would.
 */
public final class SpiderCodec {

    /** U+1F512 LOCK. People without Spidergram see it in front of the ciphertext. */
    public static final String MARKER = "🔒";

    public static final byte VERSION = 1;
    /** First byte of key-exchange envelopes (see SpiderControl). */
    public static final byte CONTROL = 2;
    public static final byte CONTEXT_MESSAGE = 1;
    public static final byte CONTEXT_DRAFT = 2;
    /** Local record of a file key, kept with a downloaded attachment (see SpiderMedia). */
    public static final byte CONTEXT_FILE = 3;

    static final int HEADER_BYTES = 1 + 4 + SpiderCrypto.NONCE_BYTES;
    private static final byte[] AAD_LABEL = "spidergram/1".getBytes(StandardCharsets.US_ASCII);
    private static final int CJK_BASE = 0x4E00;
    private static final int BITS_PER_CHAR = 14;
    private static final int MAX_WIRE_CHARS = 80_000;
    static final int MAX_BODY_BYTES = 256 * 1024;
    private static final int FLAG_DEFLATE = 1;
    private static final int FLAG_MEDIA = 2;

    private SpiderCodec() {
    }

    public static final class Envelope {
        public final int keyId;
        final byte[] header;
        final byte[] nonce;
        final byte[] sealed;

        Envelope(int keyId, byte[] header, byte[] nonce, byte[] sealed) {
            this.keyId = keyId;
            this.header = header;
            this.nonce = nonce;
            this.sealed = sealed;
        }
    }

    /** Cheap check, done for every message the app reads. */
    public static boolean looksEncrypted(String text) {
        return text != null && text.length() > MARKER.length() + 8 && text.startsWith(MARKER);
    }

    /** Returns null unless the text is a well-formed envelope of a version this build reads. */
    public static Envelope parse(String text) {
        byte[] raw = unwrapBytes(text);
        if (raw == null || raw.length < HEADER_BYTES + SpiderCrypto.TAG_BYTES + 1 || raw[0] != VERSION) {
            return null;
        }
        byte[] header = slice(raw, 0, HEADER_BYTES);
        byte[] nonce = slice(raw, 5, SpiderCrypto.NONCE_BYTES);
        byte[] sealed = slice(raw, HEADER_BYTES, raw.length - HEADER_BYTES);
        int keyId = ByteBuffer.wrap(raw, 1, 4).getInt();
        return new Envelope(keyId, header, nonce, sealed);
    }

    /** First byte of the envelope: {@link #VERSION} for messages, {@link #CONTROL} for key exchange; -1 if not ours. */
    public static int kind(String text) {
        if (!looksEncrypted(text)) {
            return -1;
        }
        int v = text.charAt(MARKER.length()) - CJK_BASE;
        if (v < 0 || v > 0x3fff) {
            return -1;
        }
        return v >>> (BITS_PER_CHAR - 8);
    }

    /** MARKER + cjk14(raw || 0x80 || 0x00*). */
    static String wrapBytes(byte[] raw) {
        byte[] out = new byte[raw.length + 1];
        System.arraycopy(raw, 0, out, 0, raw.length);
        out[raw.length] = (byte) 0x80;
        return MARKER + encodeCjk(out);
    }

    /** Inverse of {@link #wrapBytes}; null if the text is not a well-formed wrapping. */
    static byte[] unwrapBytes(String text) {
        if (!looksEncrypted(text) || text.length() > MAX_WIRE_CHARS) {
            return null;
        }
        byte[] padded = decodeCjk(text, MARKER.length());
        if (padded == null) {
            return null;
        }
        int end = padded.length;
        while (end > 0 && padded[end - 1] == 0) {
            end--;
        }
        if (end == 0 || padded[end - 1] != (byte) 0x80) {
            return null;
        }
        return slice(padded, 0, end - 1);
    }

    public static String seal(byte[] aeadKey, int keyId, byte context, long chatId, long senderId, byte[] body) {
        return seal(aeadKey, keyId, context, chatId, senderId, body, false);
    }

    /** With media = true the body is an attachment descriptor; older builds refuse those instead of misreading them. */
    public static String seal(byte[] aeadKey, int keyId, byte context, long chatId, long senderId, byte[] body, boolean media) {
        if (body.length > MAX_BODY_BYTES) {
            throw new IllegalArgumentException("body too large");
        }
        byte[] packed = deflate(body);
        int flags = media ? FLAG_MEDIA : 0;
        byte[] payload = body;
        if (packed != null && packed.length < body.length) {
            flags |= FLAG_DEFLATE;
            payload = packed;
        }
        byte[] plaintext = new byte[1 + payload.length];
        plaintext[0] = (byte) flags;
        System.arraycopy(payload, 0, plaintext, 1, payload.length);

        byte[] nonce = SpiderCrypto.randomBytes(SpiderCrypto.NONCE_BYTES);
        byte[] header = ByteBuffer.allocate(HEADER_BYTES).put(VERSION).putInt(keyId).put(nonce).array();
        byte[] sealed = SpiderCrypto.aeadSeal(aeadKey, nonce, plaintext, aad(header, context, chatId, senderId));

        byte[] out = new byte[header.length + sealed.length];
        System.arraycopy(header, 0, out, 0, header.length);
        System.arraycopy(sealed, 0, out, header.length, sealed.length);
        return wrapBytes(out);
    }

    /** Opens a text body; attachment descriptors are refused here. */
    public static byte[] open(Envelope envelope, byte[] aeadKey, byte context, long chatId, long senderId) throws SpiderCrypto.AuthenticationException {
        Opened opened = openAny(envelope, aeadKey, context, chatId, senderId);
        if (opened.media) {
            throw new SpiderCrypto.AuthenticationException();
        }
        return opened.body;
    }

    public static final class Opened {
        public final boolean media;
        public final byte[] body;

        Opened(boolean media, byte[] body) {
            this.media = media;
            this.body = body;
        }
    }

    public static Opened openAny(Envelope envelope, byte[] aeadKey, byte context, long chatId, long senderId) throws SpiderCrypto.AuthenticationException {
        byte[] plaintext = SpiderCrypto.aeadOpen(aeadKey, envelope.nonce, envelope.sealed, aad(envelope.header, context, chatId, senderId));
        if (plaintext.length < 1) {
            throw new SpiderCrypto.AuthenticationException();
        }
        int flags = plaintext[0] & 0xff;
        byte[] payload = slice(plaintext, 1, plaintext.length - 1);
        if ((flags & ~(FLAG_DEFLATE | FLAG_MEDIA)) != 0) {
            throw new SpiderCrypto.AuthenticationException();
        }
        if ((flags & FLAG_DEFLATE) != 0) {
            payload = inflate(payload);
            if (payload == null) {
                throw new SpiderCrypto.AuthenticationException();
            }
        }
        return new Opened((flags & FLAG_MEDIA) != 0, payload);
    }

    /** The largest body, in bytes, that is guaranteed to fit into maxChars without compression. */
    public static int maxBodyBytes(int maxChars) {
        long bits = (long) (maxChars - MARKER.length()) * BITS_PER_CHAR;
        long bytes = bits / 8 - 1 - HEADER_BYTES - SpiderCrypto.TAG_BYTES - 1;
        return (int) Math.max(0, Math.min(bytes, MAX_BODY_BYTES));
    }

    static byte[] aad(byte[] header, byte context, long chatId, long senderId) {
        return ByteBuffer.allocate(AAD_LABEL.length + header.length + 1 + 8 + 8)
                .put(AAD_LABEL).put(header).put(context).putLong(chatId).putLong(senderId).array();
    }

    static String encodeCjk(byte[] data) {
        int chars = (data.length * 8 + BITS_PER_CHAR - 1) / BITS_PER_CHAR;
        StringBuilder sb = new StringBuilder(chars);
        int acc = 0;
        int accBits = 0;
        for (byte b : data) {
            acc = (acc << 8) | (b & 0xff);
            accBits += 8;
            if (accBits >= BITS_PER_CHAR) {
                accBits -= BITS_PER_CHAR;
                sb.append((char) (CJK_BASE + ((acc >>> accBits) & 0x3fff)));
                acc &= (1 << accBits) - 1;
            }
        }
        if (accBits > 0) {
            sb.append((char) (CJK_BASE + ((acc << (BITS_PER_CHAR - accBits)) & 0x3fff)));
        }
        return sb.toString();
    }

    static byte[] decodeCjk(String text, int from) {
        int chars = text.length() - from;
        byte[] out = new byte[(int) ((long) chars * BITS_PER_CHAR / 8)];
        int pos = 0;
        int acc = 0;
        int accBits = 0;
        for (int i = from; i < text.length(); i++) {
            int v = text.charAt(i) - CJK_BASE;
            if (v < 0 || v > 0x3fff) {
                return null;
            }
            acc = (acc << BITS_PER_CHAR) | v;
            accBits += BITS_PER_CHAR;
            while (accBits >= 8 && pos < out.length) {
                accBits -= 8;
                out[pos++] = (byte) (acc >>> accBits);
                acc &= (1 << accBits) - 1;
            }
        }
        return out;
    }

    private static byte[] deflate(byte[] data) {
        Deflater deflater = new Deflater(Deflater.BEST_COMPRESSION, true);
        try {
            deflater.setInput(data);
            deflater.finish();
            ByteArrayOutputStream out = new ByteArrayOutputStream(data.length + 16);
            byte[] buf = new byte[4096];
            while (!deflater.finished()) {
                int n = deflater.deflate(buf);
                out.write(buf, 0, n);
                if (out.size() > data.length + 64) {
                    return null;
                }
            }
            return out.toByteArray();
        } finally {
            deflater.end();
        }
    }

    private static byte[] inflate(byte[] data) {
        Inflater inflater = new Inflater(true);
        try {
            byte[] input = new byte[data.length + 1];
            System.arraycopy(data, 0, input, 0, data.length);
            inflater.setInput(input);
            ByteArrayOutputStream out = new ByteArrayOutputStream(data.length * 3);
            byte[] buf = new byte[4096];
            while (!inflater.finished()) {
                int n = inflater.inflate(buf);
                if (n == 0 && (inflater.needsInput() || inflater.needsDictionary())) {
                    break;
                }
                out.write(buf, 0, n);
                if (out.size() > MAX_BODY_BYTES) {
                    return null;
                }
            }
            return inflater.finished() ? out.toByteArray() : null;
        } catch (DataFormatException e) {
            return null;
        } finally {
            inflater.end();
        }
    }

    static byte[] slice(byte[] src, int from, int length) {
        byte[] out = new byte[length];
        System.arraycopy(src, from, out, 0, length);
        return out;
    }
}
