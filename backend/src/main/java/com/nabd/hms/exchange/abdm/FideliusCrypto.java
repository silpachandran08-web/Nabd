package com.nabd.hms.exchange.abdm;

import javax.crypto.Cipher;
import javax.crypto.KeyAgreement;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.math.BigInteger;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.interfaces.XECPublicKey;
import java.security.spec.NamedParameterSpec;
import java.security.spec.XECPublicKeySpec;
import java.util.Arrays;
import java.util.Base64;

/**
 * IDC-058: the ABDM Fidelius envelope for a health-information push: ECDH on Curve25519 (X25519), the two 32-byte nonces XORed, the first 20 bytes of
 * the XOR as HKDF-SHA256 salt and the last 12 as the AES-256-GCM IV, no associated data, ciphertext and tag base64. A fresh sender key pair and nonce
 * per push; the private key never leaves this object. shortcut: written from the published Fidelius description, not yet checked against NHA's interop
 * vectors (the story's "crypto interop test vectors" test is open): the public key goes out as the raw 32 bytes and is accepted raw or as X.509.
 */
final class FideliusCrypto {

    /** What goes in the push's keyMaterial and entries. */
    record Encrypted(String senderPublicKey, String senderNonce, String content) {
    }

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final byte[] SPKI_PREFIX = {0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x6e, 0x03, 0x21, 0x00};

    private final KeyPair pair;
    private final byte[] senderNonce = new byte[32];
    private final byte[] key;
    private final byte[] iv;
    private boolean used;

    /** @throws IllegalArgumentException when the HIU's key or nonce is not a valid Curve25519 key / 32-byte value: nothing is encrypted */
    FideliusCrypto(String requesterPublicKey, String requesterNonce) {
        try {
            byte[] theirNonce = Base64.getDecoder().decode(requesterNonce);
            if (theirNonce.length != 32) throw new IllegalArgumentException("nonce must be 32 bytes");
            RANDOM.nextBytes(senderNonce);
            KeyPairGenerator g = KeyPairGenerator.getInstance("X25519");
            pair = g.generateKeyPair();
            KeyAgreement ka = KeyAgreement.getInstance("XDH");
            ka.init(pair.getPrivate());
            ka.doPhase(publicKey(requesterPublicKey), true);
            byte[] secret = ka.generateSecret();
            byte[] xor = new byte[32];
            for (int i = 0; i < 32; i++) xor[i] = (byte) (senderNonce[i] ^ theirNonce[i]);
            iv = Arrays.copyOfRange(xor, 20, 32);
            key = hkdf(secret, Arrays.copyOfRange(xor, 0, 20));
        } catch (GeneralSecurityException | RuntimeException e) {
            throw new IllegalArgumentException("invalid key material", e);
        }
    }

    /** One-shot: the GCM key and IV are fixed per instance, so a second call would reuse them. */
    Encrypted encrypt(byte[] plaintext) {
        if (used) throw new IllegalStateException("FideliusCrypto is one-shot");
        used = true;
        try {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, iv));
            return new Encrypted(Base64.getEncoder().encodeToString(rawPublic(pair)), Base64.getEncoder().encodeToString(senderNonce),
                    Base64.getEncoder().encodeToString(c.doFinal(plaintext)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("encryption failed", e);
        }
    }

    /** Raw 32 bytes or X.509 SubjectPublicKeyInfo (44 bytes); anything else is refused. */
    static PublicKey publicKey(String base64) throws GeneralSecurityException {
        byte[] b = Base64.getDecoder().decode(base64);
        if (b.length == 44 && Arrays.equals(Arrays.copyOf(b, 12), SPKI_PREFIX)) b = Arrays.copyOfRange(b, 12, 44);
        if (b.length != 32) throw new IllegalArgumentException("not a Curve25519 key");
        byte[] be = new byte[32];
        for (int i = 0; i < 32; i++) be[i] = b[31 - i];
        be[0] &= 0x7f; // RFC 7748: the top bit of the last byte is masked
        return KeyFactory.getInstance("XDH").generatePublic(new XECPublicKeySpec(NamedParameterSpec.X25519, new BigInteger(1, be)));
    }

    /** RFC 5869 with SHA-256 and empty info: one output block is the 32-byte AES key. */
    private static byte[] hkdf(byte[] ikm, byte[] salt) throws GeneralSecurityException {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(salt, "HmacSHA256"));
        byte[] prk = mac.doFinal(ikm);
        mac.init(new SecretKeySpec(prk, "HmacSHA256"));
        mac.update((byte) 1);
        return mac.doFinal();
    }

    /** The receiver's side, for the round-trip test: same derivation from its private key and the sender's public key and nonce. */
    static byte[] decrypt(KeyPair receiver, byte[] receiverNonce, String senderPublicKey, String senderNonce, String content) throws GeneralSecurityException {
        byte[] theirNonce = Base64.getDecoder().decode(senderNonce);
        KeyAgreement ka = KeyAgreement.getInstance("XDH");
        ka.init(receiver.getPrivate());
        ka.doPhase(publicKey(senderPublicKey), true);
        byte[] xor = new byte[32];
        for (int i = 0; i < 32; i++) xor[i] = (byte) (theirNonce[i] ^ receiverNonce[i]);
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(hkdf(ka.generateSecret(), Arrays.copyOfRange(xor, 0, 20)), "AES"), new GCMParameterSpec(128, Arrays.copyOfRange(xor, 20, 32)));
        return c.doFinal(Base64.getDecoder().decode(content));
    }

    /** The raw 32-byte u-coordinate, little endian (RFC 7748). */
    static byte[] rawPublic(KeyPair p) {
        byte[] be = ((XECPublicKey) p.getPublic()).getU().toByteArray();
        byte[] le = new byte[32];
        for (int i = 0; i < be.length && i < 32; i++) le[i] = be[be.length - 1 - i];
        return le;
    }
}
