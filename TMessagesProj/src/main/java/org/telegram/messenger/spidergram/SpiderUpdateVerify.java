/*
 * Spidergram: Ed25519 signature verification and payload framing for signed update manifests (A1).
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;

/**
 * Verifies detached Ed25519 signatures ({@code update.json.sig}) over the exact raw bytes of
 * {@code update.json}.
 *
 * <p>Signed message layout (identical on Android and Desktop):
 * <pre>
 *   "spidergram/update/1\0" || platform_ascii || "\0" || exact_bytes_of_update_json
 * </pre>
 * where {@code platform_ascii} is {@code "android"} or {@code "desktop"}.
 *
 * <p>Two hardcoded 32-byte Ed25519 public keys are embedded: primary (kept inside Android Keystore
 * on the owner's phone) and backup (written once on paper and wiped from the phone). Until real
 * release keys are generated on the owner's phone and embedded here, the placeholder all-zero keys
 * fail closed and reject every signature.
 */
public final class SpiderUpdateVerify {

    public static final String PLATFORM_ANDROID = "android";
    public static final String PLATFORM_DESKTOP = "desktop";

    private static final byte[] DOMAIN_PREFIX = "spidergram/update/1\0".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] BACKUP_CHECK_PREFIX = "spidergram/update/backup-check/1\0".getBytes(StandardCharsets.US_ASCII);

    /**
     * Primary 32-byte Ed25519 public key (64 hex chars).
     * Replace with the public key generated on the owner's phone before public release.
     * All-zero placeholder fails closed.
     */
    public static final String PRIMARY_PUBLIC_KEY_HEX =
            "0000000000000000000000000000000000000000000000000000000000000000";

    /**
     * Backup 32-byte Ed25519 public key (64 hex chars).
     * Replace with the backup public key generated on the owner's phone before public release.
     * All-zero placeholder fails closed.
     */
    public static final String BACKUP_PUBLIC_KEY_HEX =
            "0000000000000000000000000000000000000000000000000000000000000000";

    private static final byte[] PRIMARY_PUBLIC_KEY = parseHex(PRIMARY_PUBLIC_KEY_HEX, 32);
    private static final byte[] BACKUP_PUBLIC_KEY = parseHex(BACKUP_PUBLIC_KEY_HEX, 32);

    private static final char[] HEX_LOWER = "0123456789abcdef".toCharArray();
    private static final char[] HEX_UPPER = "0123456789ABCDEF".toCharArray();
    private static final char[] B64_ALPHABET =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".toCharArray();

    private SpiderUpdateVerify() {
    }

    /** True once at least one real (non-zero) 32-byte Ed25519 public key is embedded. */
    public static boolean hasConfiguredKeys() {
        return !isAllZero(PRIMARY_PUBLIC_KEY) || !isAllZero(BACKUP_PUBLIC_KEY);
    }

    public static boolean isAllZero(byte[] data) {
        if (data == null || data.length == 0) {
            return true;
        }
        int acc = 0;
        for (byte b : data) {
            acc |= (b & 0xff);
        }
        return acc == 0;
    }

    /** Builds the canonical domain-separated payload bytes signed by Ed25519. */
    public static byte[] buildSigningPayload(String platform, byte[] updateJsonBytes) {
        if (updateJsonBytes == null || updateJsonBytes.length == 0) {
            return null;
        }
        if (!PLATFORM_ANDROID.equals(platform) && !PLATFORM_DESKTOP.equals(platform)) {
            return null;
        }
        byte[] platBytes = platform.getBytes(StandardCharsets.US_ASCII);
        byte[] out = new byte[DOMAIN_PREFIX.length + platBytes.length + 1 + updateJsonBytes.length];
        int pos = 0;
        System.arraycopy(DOMAIN_PREFIX, 0, out, pos, DOMAIN_PREFIX.length);
        pos += DOMAIN_PREFIX.length;
        System.arraycopy(platBytes, 0, out, pos, platBytes.length);
        pos += platBytes.length;
        out[pos++] = 0x00;
        System.arraycopy(updateJsonBytes, 0, out, pos, updateJsonBytes.length);
        return out;
    }

    /**
     * Parses a detached signature file ({@code update.json.sig}):
     * accepts raw 64-byte binary Ed25519 signatures, trimmed UTF-8 standard/URL base64,
     * or 128-character hex. Returns null if malformed.
     */
    public static byte[] parseSignature(byte[] rawOrEncoded) {
        if (rawOrEncoded == null || rawOrEncoded.length == 0 || rawOrEncoded.length > 512) {
            return null;
        }
        if (rawOrEncoded.length == SpiderPq.ED25519_SIGNATURE_BYTES) {
            return Arrays.copyOf(rawOrEncoded, rawOrEncoded.length);
        }
        String text = new String(rawOrEncoded, StandardCharsets.UTF_8).trim();
        if (text.isEmpty()) {
            return null;
        }
        // Strip internal whitespace/newlines from pasted signatures.
        StringBuilder clean = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (!Character.isWhitespace(c)) {
                clean.append(c);
            }
        }
        String s = clean.toString();
        if (s.length() == 128) {
            byte[] hex = parseHex(s, SpiderPq.ED25519_SIGNATURE_BYTES);
            if (hex != null) {
                return hex;
            }
        }
        byte[] decoded = decodeBase64(s);
        if (decoded != null && decoded.length == SpiderPq.ED25519_SIGNATURE_BYTES) {
            return decoded;
        }
        return null;
    }

    /** Verifies {@code update.json} against the embedded primary and backup Ed25519 public keys. */
    public static boolean verify(byte[] updateJsonBytes, byte[] sigBytes, String platform) {
        return verifyWithKeys(updateJsonBytes, sigBytes, platform, PRIMARY_PUBLIC_KEY, BACKUP_PUBLIC_KEY);
    }

    /** Verifies {@code update.json} against explicit primary and backup public keys (testable). */
    public static boolean verifyWithKeys(
            byte[] updateJsonBytes,
            byte[] sigBytes,
            String platform,
            byte[] primaryPublicKey,
            byte[] backupPublicKey
    ) {
        byte[] sig = parseSignature(sigBytes);
        if (sig == null) {
            return false;
        }
        byte[] payload = buildSigningPayload(platform, updateJsonBytes);
        if (payload == null) {
            return false;
        }
        if (primaryPublicKey != null
                && primaryPublicKey.length == SpiderPq.ED25519_PUBLIC_BYTES
                && !isAllZero(primaryPublicKey)
                && SpiderPq.ed25519Verify(primaryPublicKey, payload, sig)) {
            return true;
        }
        return backupPublicKey != null
                && backupPublicKey.length == SpiderPq.ED25519_PUBLIC_BYTES
                && !isAllZero(backupPublicKey)
                && SpiderPq.ed25519Verify(backupPublicKey, payload, sig);
    }

    /** Signs exact {@code update.json} bytes for the specified platform using a 32-byte Ed25519 seed. */
    public static byte[] signPayload(byte[] ed25519PrivateSeed, String platform, byte[] updateJsonBytes) {
        if (ed25519PrivateSeed == null || ed25519PrivateSeed.length != 32) {
            return null;
        }
        byte[] payload = buildSigningPayload(platform, updateJsonBytes);
        if (payload == null) {
            return null;
        }
        return SpiderPq.ed25519Sign(ed25519PrivateSeed, payload);
    }

    /**
     * Formats a 32-byte backup Ed25519 private seed as 17 uppercase 4-hex groups (16 seed + 1 checksum)
     * suitable for writing on paper.
     */
    public static String formatBackupPaperCode(byte[] seed32) {
        if (seed32 == null || seed32.length != 32) {
            return null;
        }
        byte[] check = backupChecksum(seed32);
        byte[] all = new byte[34];
        System.arraycopy(seed32, 0, all, 0, 32);
        all[32] = check[0];
        all[33] = check[1];
        StringBuilder sb = new StringBuilder(17 * 5);
        for (int i = 0; i < 34; i += 2) {
            if (i > 0) {
                sb.append((i % 8 == 0) ? '\n' : '-');
            }
            sb.append(HEX_UPPER[(all[i] >>> 4) & 0x0f]);
            sb.append(HEX_UPPER[all[i] & 0x0f]);
            sb.append(HEX_UPPER[(all[i + 1] >>> 4) & 0x0f]);
            sb.append(HEX_UPPER[all[i + 1] & 0x0f]);
        }
        Arrays.fill(all, (byte) 0);
        return sb.toString();
    }

    /** Parses and checksum-validates a paper backup key back into a 32-byte Ed25519 seed. */
    public static byte[] parseBackupPaperCode(String text) {
        if (text == null) {
            return null;
        }
        StringBuilder hex = new StringBuilder(68);
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (Character.isWhitespace(c) || c == '-' || c == '\u2014' || c == '\u2013') {
                continue;
            }
            hex.append(c);
        }
        byte[] all = parseHex(hex.toString(), 34);
        if (all == null) {
            return null;
        }
        byte[] seed = Arrays.copyOf(all, 32);
        byte[] expected = backupChecksum(seed);
        boolean ok = (all[32] == expected[0]) && (all[33] == expected[1]);
        Arrays.fill(all, (byte) 0);
        if (!ok) {
            Arrays.fill(seed, (byte) 0);
            return null;
        }
        return seed;
    }

    private static byte[] backupChecksum(byte[] seed32) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update(BACKUP_CHECK_PREFIX);
            md.update(seed32);
            byte[] d = md.digest();
            return new byte[]{d[0], d[1]};
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    public static byte[] parseHex(String hex, int expectedBytes) {
        if (hex == null || hex.length() != expectedBytes * 2) {
            return null;
        }
        byte[] out = new byte[expectedBytes];
        for (int i = 0; i < expectedBytes; i++) {
            int hi = hexDigit(hex.charAt(i * 2));
            int lo = hexDigit(hex.charAt(i * 2 + 1));
            if (hi < 0 || lo < 0) {
                return null;
            }
            out[i] = (byte) ((hi << 4) | lo);
        }
        return out;
    }

    private static int hexDigit(char c) {
        if (c >= '0' && c <= '9') return c - '0';
        if (c >= 'a' && c <= 'f') return c - 'a' + 10;
        if (c >= 'A' && c <= 'F') return c - 'A' + 10;
        return -1;
    }

    public static String toHex(byte[] bytes) {
        if (bytes == null) {
            return "";
        }
        char[] out = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xff;
            out[i * 2] = HEX_LOWER[v >>> 4];
            out[i * 2 + 1] = HEX_LOWER[v & 0x0f];
        }
        return new String(out);
    }

    /** Pure-Java RFC 4648 standard Base64 encoder (no line breaks). */
    public static String toBase64(byte[] data) {
        if (data == null || data.length == 0) {
            return "";
        }
        StringBuilder out = new StringBuilder(((data.length + 2) / 3) * 4);
        int i = 0;
        while (i < data.length) {
            int b0 = data[i++] & 0xff;
            int b1 = i < data.length ? (data[i++] & 0xff) : -1;
            int b2 = i < data.length ? (data[i++] & 0xff) : -1;
            out.append(B64_ALPHABET[b0 >>> 2]);
            out.append(B64_ALPHABET[((b0 & 0x03) << 4) | (b1 >= 0 ? (b1 >>> 4) : 0)]);
            out.append(b1 >= 0 ? B64_ALPHABET[((b1 & 0x0f) << 2) | (b2 >= 0 ? (b2 >>> 6) : 0)] : '=');
            out.append(b2 >= 0 ? B64_ALPHABET[b2 & 0x3f] : '=');
        }
        return out.toString();
    }

    /** Pure-Java RFC 4648 standard & URL-safe Base64 decoder. Returns null on invalid input. */
    public static byte[] decodeBase64(String input) {
        if (input == null || input.isEmpty()) {
            return null;
        }
        String s = input.replace('-', '+').replace('_', '/');
        int rem = s.length() % 4;
        if (rem == 1) {
            return null;
        }
        if (rem == 2) {
            s = s + "==";
        } else if (rem == 3) {
            s = s + "=";
        }
        int len = s.length();
        int pad = 0;
        if (s.endsWith("==")) pad = 2;
        else if (s.endsWith("=")) pad = 1;
        int outLen = (len / 4) * 3 - pad;
        if (outLen <= 0) {
            return null;
        }
        byte[] out = new byte[outLen];
        int o = 0;
        for (int i = 0; i < len; i += 4) {
            int c0 = b64Val(s.charAt(i));
            int c1 = b64Val(s.charAt(i + 1));
            int c2 = s.charAt(i + 2) == '=' ? -2 : b64Val(s.charAt(i + 2));
            int c3 = s.charAt(i + 3) == '=' ? -2 : b64Val(s.charAt(i + 3));
            if (c0 < 0 || c1 < 0 || c2 == -1 || c3 == -1) {
                return null;
            }
            if ((c2 == -2 || c3 == -2) && i + 4 != len) {
                return null;
            }
            int triple = (c0 << 18) | (c1 << 12) | ((c2 >= 0 ? c2 : 0) << 6) | (c3 >= 0 ? c3 : 0);
            out[o++] = (byte) ((triple >>> 16) & 0xff);
            if (c2 >= 0 && o < outLen) {
                out[o++] = (byte) ((triple >>> 8) & 0xff);
            }
            if (c3 >= 0 && o < outLen) {
                out[o++] = (byte) (triple & 0xff);
            }
        }
        return o == outLen ? out : null;
    }

    private static int b64Val(char c) {
        if (c >= 'A' && c <= 'Z') return c - 'A';
        if (c >= 'a' && c <= 'z') return c - 'a' + 26;
        if (c >= '0' && c <= '9') return c - '0' + 52;
        if (c == '+') return 62;
        if (c == '/') return 63;
        return -1;
    }
}
