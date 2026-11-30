/*
 * Spidergram: end-to-end encryption for chosen Telegram group chats.
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram;

import org.bouncycastle.crypto.InvalidCipherTextException;
import org.bouncycastle.crypto.digests.SHA256Digest;
import org.bouncycastle.crypto.engines.AESEngine;
import org.bouncycastle.crypto.generators.HKDFBytesGenerator;
import org.bouncycastle.crypto.modes.GCMSIVBlockCipher;
import org.bouncycastle.crypto.params.AEADParameters;
import org.bouncycastle.crypto.params.HKDFParameters;
import org.bouncycastle.crypto.params.KeyParameter;

import java.security.MessageDigest;
import java.security.SecureRandom;

/**
 * The cryptographic primitives Spidergram uses, ported one to one from the Styx messenger
 * (app.styx.crypto.Crypto): AES-256-GCM-SIV (RFC 8452) and HKDF-SHA256 (RFC 5869), both from
 * Bouncy Castle. Nothing here is implemented by hand, so the whole cryptographic surface fits on
 * one screen.
 */
public final class SpiderCrypto {

    public static final int KEY_BYTES = 32;
    public static final int NONCE_BYTES = 12;
    public static final int TAG_BYTES = 16;

    private static final SecureRandom random = new SecureRandom();

    private SpiderCrypto() {
    }

    public static final class AuthenticationException extends Exception {
        public AuthenticationException() {
            super("authentication failed");
        }
    }

    public static byte[] randomBytes(int count) {
        byte[] out = new byte[count];
        random.nextBytes(out);
        return out;
    }

    /** HKDF-SHA256. A null salt means HashLen zero bytes. */
    public static byte[] hkdf(byte[] ikm, byte[] salt, byte[] info, int length) {
        HKDFBytesGenerator generator = new HKDFBytesGenerator(new SHA256Digest());
        generator.init(new HKDFParameters(ikm, salt, info));
        byte[] out = new byte[length];
        generator.generateBytes(out, 0, length);
        return out;
    }

    public static byte[] aeadSeal(byte[] key, byte[] nonce, byte[] plaintext, byte[] aad) {
        try {
            return aead(true, key, nonce, plaintext, aad);
        } catch (InvalidCipherTextException e) {
            throw new IllegalStateException(e);
        }
    }

    public static byte[] aeadOpen(byte[] key, byte[] nonce, byte[] ciphertext, byte[] aad) throws AuthenticationException {
        if (ciphertext.length < TAG_BYTES) {
            throw new AuthenticationException();
        }
        try {
            return aead(false, key, nonce, ciphertext, aad);
        } catch (InvalidCipherTextException | IllegalStateException e) {
            throw new AuthenticationException();
        }
    }

    public static boolean constantTimeEquals(byte[] a, byte[] b) {
        return MessageDigest.isEqual(a, b);
    }

    private static byte[] aead(boolean encrypt, byte[] key, byte[] nonce, byte[] input, byte[] aad) throws InvalidCipherTextException {
        if (key.length != KEY_BYTES || nonce.length != NONCE_BYTES) {
            throw new IllegalArgumentException("bad key or nonce size");
        }
        GCMSIVBlockCipher cipher = new GCMSIVBlockCipher(AESEngine.newInstance());
        cipher.init(encrypt, new AEADParameters(new KeyParameter(key), TAG_BYTES * 8, nonce, aad));
        byte[] out = new byte[cipher.getOutputSize(input.length)];
        int written = cipher.processBytes(input, 0, input.length, out, 0);
        int total = written + cipher.doFinal(out, written);
        if (total == out.length) {
            return out;
        }
        byte[] trimmed = new byte[total];
        System.arraycopy(out, 0, trimmed, 0, total);
        return trimmed;
    }
}
