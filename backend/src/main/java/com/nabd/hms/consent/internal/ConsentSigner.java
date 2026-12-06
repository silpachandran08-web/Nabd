package com.nabd.hms.consent.internal;

import com.nabd.hms.common.Jcs;
import com.nabd.hms.common.OpaqueTokens;
import com.nabd.hms.shared.rxsign.RxSigningKeys;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;

/**
 * IDC-040: the consent artefact body is put in RFC 8785 (JCS) form, hashed with SHA-256 and signed as a detached JWS (RFC 7515 appendix F,
 * header.."signature", ES256, raw r||s) with the region's key: the JWKS pattern of the Rx QR and deletion-certificate keys, under
 * app.consent.keys-file / keys-json (CONSENT_KEYS_FILE / CONSENT_KEYS_JSON). One deployment is one region, so the configured key is the
 * region's key. NOT MET here: the key is a mounted secret read into the process, not a KMS key that never leaves the KMS (an infra
 * step: swap {@link RxSigningKeys} for a KMS-backed signer behind this class). Keys load on first use: prod refuses to sign without them.
 */
@Component
public class ConsentSigner {

    static final String MISSING = "Consent signing keys are not configured: set CONSENT_KEYS_FILE (path of the mounted secret) or "
            + "CONSENT_KEYS_JSON (a JWKS with 1+ EC P-256 private keys with kids).";

    public record Signed(String canonical, String bodyHash, String jws, String kid) {
    }

    private static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();

    private final Environment env;
    private volatile RxSigningKeys keys;

    ConsentSigner(Environment env) {
        this.env = env;
    }

    RxSigningKeys keys() {
        RxSigningKeys k = keys;
        if (k == null) {
            synchronized (this) {
                if (keys == null) keys = new RxSigningKeys(env, "app.consent", MISSING);
                k = keys;
            }
        }
        return k;
    }

    /** sha256 hex of the JCS form: what approvals and activation are bound to. */
    public static String hashOf(Map<String, Object> body) {
        return OpaqueTokens.sha256Hex(Jcs.canonical(body));
    }

    public Signed sign(Map<String, Object> body) {
        String canonical = Jcs.canonical(body);
        String kid = keys().activeKid();
        String header = B64.encodeToString(("{\"alg\":\"ES256\",\"kid\":\"" + kid + "\"}").getBytes(StandardCharsets.UTF_8));
        byte[] sig = keys().sign((header + "." + B64.encodeToString(canonical.getBytes(StandardCharsets.UTF_8))).getBytes(StandardCharsets.US_ASCII));
        return new Signed(canonical, OpaqueTokens.sha256Hex(canonical), header + ".." + B64.encodeToString(sig), kid);
    }

    /** True only when the detached JWS is ES256, names a known kid and signs exactly this body. */
    public boolean verify(String jws, Map<String, Object> body) {
        try {
            String[] p = jws.split("\\.", -1);
            if (p.length != 3 || !p[1].isEmpty()) return false;
            String h = new String(Base64.getUrlDecoder().decode(p[0]), StandardCharsets.UTF_8);
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("^\\{\"alg\":\"ES256\",\"kid\":\"([^\"\\\\]+)\"}$").matcher(h);
            if (!m.matches()) return false;
            String input = p[0] + "." + B64.encodeToString(Jcs.canonical(body).getBytes(StandardCharsets.UTF_8));
            return keys().verify(m.group(1), input.getBytes(StandardCharsets.US_ASCII), Base64.getUrlDecoder().decode(p[2]));
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /** Public parts only: how a relying party verifies an artefact. */
    public Map<String, Object> publicJwks() {
        return keys().publicJwks();
    }
}
