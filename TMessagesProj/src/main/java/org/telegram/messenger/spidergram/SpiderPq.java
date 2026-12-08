/*
 * Spidergram: end-to-end encryption for chosen Telegram group chats.
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram;

import org.bouncycastle.crypto.agreement.X25519Agreement;
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters;
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters;
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters;
import org.bouncycastle.crypto.params.X25519PublicKeyParameters;
import org.bouncycastle.crypto.signers.Ed25519Signer;
import org.bouncycastle.pqc.crypto.mlkem.MLKEMExtractor;
import org.bouncycastle.pqc.crypto.mlkem.MLKEMGenerator;
import org.bouncycastle.pqc.crypto.mlkem.MLKEMKeyGenerationParameters;
import org.bouncycastle.pqc.crypto.mlkem.MLKEMKeyPairGenerator;
import org.bouncycastle.pqc.crypto.mlkem.MLKEMParameters;
import org.bouncycastle.pqc.crypto.mlkem.MLKEMPrivateKeyParameters;
import org.bouncycastle.pqc.crypto.mlkem.MLKEMPublicKeyParameters;
import org.bouncycastle.crypto.AsymmetricCipherKeyPair;
import org.bouncycastle.crypto.SecretWithEncapsulation;

import java.security.SecureRandom;

/**
 * Public-key primitives for the automatic key exchange: X25519, Ed25519 and ML-KEM-768 (FIPS 203),
 * all from Bouncy Castle.
 * X25519 and ML-KEM are always used together (hybrid), so the exchange stays secure if either
 * one is broken, including by a quantum computer.
 */
final class SpiderPq {

    static final int X25519_BYTES = 32;
    static final int ED25519_PUBLIC_BYTES = 32;
    static final int ED25519_SIGNATURE_BYTES = 64;
    static final int MLKEM_PUBLIC_BYTES = 1184;
    static final int MLKEM_CIPHERTEXT_BYTES = 1088;

    private static final SecureRandom random = new SecureRandom();
    /** Fixed valid X25519 scalar used only to validate incoming X25519 public keys against low-order points. */
    private static final byte[] X25519_CHECK_SCALAR = new byte[]{
            0x48, 0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77,
            0x18, 0x29, 0x3a, 0x4b, 0x5c, 0x6d, 0x7e, 0x0f,
            0x10, 0x21, 0x32, 0x43, 0x54, 0x65, 0x76, 0x07,
            0x08, 0x19, 0x2a, 0x3b, 0x4c, 0x5d, 0x6e, 0x5f
    };

    private SpiderPq() {
    }

    /** True if {@code publicKey} is a valid 32-byte X25519 key (not a low-order point). */
    static boolean isValidX25519Public(byte[] publicKey) {
        if (publicKey == null || publicKey.length != X25519_BYTES) {
            return false;
        }
        try {
            x25519(X25519_CHECK_SCALAR, publicKey);
            return true;
        } catch (SpiderCrypto.AuthenticationException e) {
            return false;
        }
    }

    /** FIPS 203 ML-KEM-768 encapsulation key check: exact length and every 12-bit coefficient < 3329. */
    static boolean isValidMlKemPublic(byte[] publicKey) {
        if (publicKey == null || publicKey.length != MLKEM_PUBLIC_BYTES) {
            return false;
        }
        // 3 polynomials * 256 coefficients = 768 12-bit integers packed into the first 1152 bytes.
        for (int i = 0; i < 1152; i += 3) {
            int b0 = publicKey[i] & 0xff;
            int b1 = publicKey[i + 1] & 0xff;
            int b2 = publicKey[i + 2] & 0xff;
            int c0 = b0 | ((b1 & 0x0f) << 8);
            int c1 = (b1 >>> 4) | (b2 << 4);
            if (c0 >= 3329 || c1 >= 3329) {
                return false;
            }
        }
        return true;
    }

    static final class KeyPair {
        final byte[] privateKey;
        final byte[] publicKey;

        KeyPair(byte[] privateKey, byte[] publicKey) {
            this.privateKey = privateKey;
            this.publicKey = publicKey;
        }
    }

    static KeyPair x25519Generate() {
        X25519PrivateKeyParameters priv = new X25519PrivateKeyParameters(random);
        return new KeyPair(priv.getEncoded(), priv.generatePublicKey().getEncoded());
    }

    static byte[] x25519Public(byte[] privateKey) {
        return new X25519PrivateKeyParameters(privateKey, 0).generatePublicKey().getEncoded();
    }

    /** Rejects the all-zero output of low-order public keys. */
    static byte[] x25519(byte[] privateKey, byte[] publicKey) throws SpiderCrypto.AuthenticationException {
        if (privateKey.length != X25519_BYTES || publicKey.length != X25519_BYTES) {
            throw new SpiderCrypto.AuthenticationException();
        }
        byte[] out = new byte[X25519_BYTES];
        try {
            X25519Agreement agreement = new X25519Agreement();
            agreement.init(new X25519PrivateKeyParameters(privateKey, 0));
            agreement.calculateAgreement(new X25519PublicKeyParameters(publicKey, 0), out, 0);
        } catch (RuntimeException e) {
            throw new SpiderCrypto.AuthenticationException();
        }
        int acc = 0;
        for (byte b : out) {
            acc |= b;
        }
        if (acc == 0) {
            throw new SpiderCrypto.AuthenticationException();
        }
        return out;
    }

    static KeyPair ed25519Generate() {
        Ed25519PrivateKeyParameters priv = new Ed25519PrivateKeyParameters(random);
        return new KeyPair(priv.getEncoded(), priv.generatePublicKey().getEncoded());
    }

    static byte[] ed25519Public(byte[] privateKey) {
        return new Ed25519PrivateKeyParameters(privateKey, 0).generatePublicKey().getEncoded();
    }

    static byte[] ed25519Sign(byte[] privateKey, byte[] message) {
        Ed25519Signer signer = new Ed25519Signer();
        signer.init(true, new Ed25519PrivateKeyParameters(privateKey, 0));
        signer.update(message, 0, message.length);
        return signer.generateSignature();
    }

    static boolean ed25519Verify(byte[] publicKey, byte[] message, byte[] signature) {
        if (publicKey == null || signature == null || publicKey.length != ED25519_PUBLIC_BYTES || signature.length != ED25519_SIGNATURE_BYTES) {
            return false;
        }
        try {
            Ed25519Signer signer = new Ed25519Signer();
            signer.init(false, new Ed25519PublicKeyParameters(publicKey, 0));
            signer.update(message, 0, message.length);
            return signer.verifySignature(signature);
        } catch (RuntimeException e) {
            return false;
        }
    }

    static KeyPair mlKemGenerate() {
        MLKEMKeyPairGenerator generator = new MLKEMKeyPairGenerator();
        generator.init(new MLKEMKeyGenerationParameters(random, MLKEMParameters.ml_kem_768));
        AsymmetricCipherKeyPair pair = generator.generateKeyPair();
        return new KeyPair(((MLKEMPrivateKeyParameters) pair.getPrivate()).getEncoded(), ((MLKEMPublicKeyParameters) pair.getPublic()).getEncoded());
    }

    /** Returns {ciphertext, sharedSecret}. */
    static byte[][] mlKemEncapsulate(byte[] publicKey) {
        if (publicKey.length != MLKEM_PUBLIC_BYTES) {
            throw new IllegalArgumentException("bad ML-KEM public key");
        }
        SecretWithEncapsulation result = new MLKEMGenerator(random).generateEncapsulated(new MLKEMPublicKeyParameters(MLKEMParameters.ml_kem_768, publicKey));
        try {
            return new byte[][]{result.getEncapsulation().clone(), result.getSecret().clone()};
        } finally {
            try {
                result.destroy();
            } catch (Exception ignore) {
            }
        }
    }

    static byte[] mlKemDecapsulate(byte[] privateKey, byte[] ciphertext) throws SpiderCrypto.AuthenticationException {
        if (ciphertext.length != MLKEM_CIPHERTEXT_BYTES) {
            throw new SpiderCrypto.AuthenticationException();
        }
        try {
            return new MLKEMExtractor(new MLKEMPrivateKeyParameters(MLKEMParameters.ml_kem_768, privateKey)).extractSecret(ciphertext);
        } catch (RuntimeException e) {
            throw new SpiderCrypto.AuthenticationException();
        }
    }
}
