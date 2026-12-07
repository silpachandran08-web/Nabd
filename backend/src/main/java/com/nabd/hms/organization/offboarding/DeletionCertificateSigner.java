package com.nabd.hms.organization.offboarding;

import com.nabd.hms.common.Jcs;
import com.nabd.hms.common.OpaqueTokens;
import com.nabd.hms.shared.rxsign.RxSigningKeys;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;

/**
 * ADM-016: signs a deletion certificate. The certificate is put in RFC 8785 (JCS) form and signed with ES256 (raw r||s,
 * base64url) by Nabd's deletion-certificate key: the same JWKS pattern as the Rx QR keys ({@link RxSigningKeys}), under
 * app.deletion-cert.keys-file / keys-json (DELETION_CERT_KEYS_FILE / DELETION_CERT_KEYS_JSON). No key lives in code.
 * The keys load on first use, so the prod profile refuses to SIGN without them rather than to boot; the erasure worker asks
 * for them before it erases anything. Outside prod a fresh key per boot is used (certificates stop verifying after a restart).
 */
@Component
public class DeletionCertificateSigner {

    static final String MISSING = "Deletion-certificate signing keys are not configured: set DELETION_CERT_KEYS_FILE (path of the "
            + "mounted secret) or DELETION_CERT_KEYS_JSON (a JWKS with 1+ EC P-256 private keys with kids).";

    public record Signed(String canonical, String sha256, String signature, String kid) {
    }

    private final Environment env;
    private volatile RxSigningKeys keys;

    DeletionCertificateSigner(Environment env) {
        this.env = env;
    }

    /** Throws IllegalStateException under the prod profile when no key is configured. */
    RxSigningKeys keys() {
        RxSigningKeys k = keys;
        if (k == null) {
            synchronized (this) {
                if (keys == null) keys = new RxSigningKeys(env, "app.deletion-cert", MISSING);
                k = keys;
            }
        }
        return k;
    }

    Signed sign(Map<String, Object> certificate) {
        String canonical = canonical(certificate);
        byte[] signature = keys().sign(canonical.getBytes(StandardCharsets.UTF_8));
        return new Signed(canonical, OpaqueTokens.sha256Hex(canonical), Base64.getUrlEncoder().withoutPadding().encodeToString(signature), keys().activeKid());
    }

    boolean verify(String kid, Map<String, Object> certificate, String signature) {
        try {
            return keys().verify(kid, canonical(certificate).getBytes(StandardCharsets.UTF_8), Base64.getUrlDecoder().decode(signature));
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    Map<String, Object> publicJwks() {
        return keys().publicJwks();
    }

    /** RFC 8785 (see {@link Jcs}); kept here because the offboarding code and its tests call it. */
    static String canonical(Object v) {
        return Jcs.canonical(v);
    }
}
