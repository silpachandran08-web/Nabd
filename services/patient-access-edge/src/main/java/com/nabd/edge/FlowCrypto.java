package com.nabd.edge;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.OAEPParameterSpec;
import javax.crypto.spec.PSource;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.PrivateKey;
import java.security.KeyFactory;
import java.security.spec.MGF1ParameterSpec;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Base64;

/**
 * COM-047: Meta's WhatsApp Flows endpoint encryption. Each request carries an AES-128 key wrapped with our RSA public key (OAEP,
 * SHA-256), an IV and the AES-GCM sealed body; the answer is sealed with the SAME key and the bit-flipped IV. The private key comes from
 * the secret store (a PKCS#8 DER key, base64) and never leaves this object; nothing decrypted is logged.
 */
final class FlowCrypto {

    /** The request, opened; the key and IV are kept to seal the answer. */
    record Opened(JsonNode body, byte[] aesKey, byte[] iv) {
    }

    /** Anything that stops a request being opened: Meta is told 421 so it fetches our public key again. */
    static final class CannotOpen extends RuntimeException {
        CannotOpen(Throwable cause) {
            super("flow request could not be decrypted", cause);
        }
    }

    private final PrivateKey key;
    private final ObjectMapper json;

    FlowCrypto(String privateKeyBase64, ObjectMapper json) {
        this.json = json;
        try {
            this.key = KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(Base64.getMimeDecoder().decode(privateKeyBase64.strip())));
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            throw new IllegalStateException("edge.flow.private-key is not a base64 PKCS#8 RSA key");
        }
    }

    Opened open(byte[] requestBody) {
        try {
            JsonNode n = json.readTree(requestBody);
            byte[] wrapped = Base64.getDecoder().decode(n.path("encrypted_aes_key").asString(""));
            byte[] iv = Base64.getDecoder().decode(n.path("initial_vector").asString(""));
            byte[] data = Base64.getDecoder().decode(n.path("encrypted_flow_data").asString(""));
            Cipher rsa = Cipher.getInstance("RSA/ECB/OAEPPadding");
            rsa.init(Cipher.DECRYPT_MODE, key, new OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT));
            byte[] aes = rsa.doFinal(wrapped);
            Cipher gcm = Cipher.getInstance("AES/GCM/NoPadding");
            gcm.init(Cipher.DECRYPT_MODE, new SecretKeySpec(aes, "AES"), new GCMParameterSpec(128, iv));
            return new Opened(json.readTree(gcm.doFinal(data)), aes, iv);
        } catch (GeneralSecurityException | RuntimeException e) {
            throw new CannotOpen(e);
        }
    }

    /** base64(ciphertext + tag), the plain-text body Meta expects back. */
    String seal(Opened request, String answerJson) {
        try {
            byte[] flipped = new byte[request.iv().length];
            for (int i = 0; i < flipped.length; i++) {
                flipped[i] = (byte) ~request.iv()[i];
            }
            Cipher gcm = Cipher.getInstance("AES/GCM/NoPadding");
            gcm.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(request.aesKey(), "AES"), new GCMParameterSpec(128, flipped));
            return Base64.getEncoder().encodeToString(gcm.doFinal(answerJson.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
