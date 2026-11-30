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
 * Public-key primitives for the automatic key exchange, ported from the Styx messenger
 * (app.styx.crypto.Crypto): X25519, Ed25519 and ML-KEM-768 (FIPS 203), all from Bouncy Castle.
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

    private SpiderPq() {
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
