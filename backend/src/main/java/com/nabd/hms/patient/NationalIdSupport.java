package com.nabd.hms.patient;

import com.nabd.hms.common.ApiException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * ACC-036: id-document rules shared by registration, patch and the verify endpoint. The number is only ever
 * stored sealed (patients.national_id_enc); duplicates are found through a keyed hash (HMAC-SHA256, per tenant and type),
 * so the number is never indexed or compared in clear. Nothing here logs or returns the number.
 */
@Component
public class NationalIdSupport {

    public static final String EMIRATES_ID = "emirates_id";

    private static final ObjectMapper JSON = new ObjectMapper();

    private final JdbcTemplate jdbc;
    private final byte[] hashKey;
    private final byte[] bridgeKey;

    NationalIdSupport(JdbcTemplate jdbc,
                      @Value("${app.identity.blind-index-key:}") String hashKey,
                      @Value("${app.patient.eid-bridge-key:}") String bridgeKey) {
        this.jdbc = jdbc;
        this.hashKey = hashKey.getBytes(StandardCharsets.UTF_8);
        this.bridgeKey = bridgeKey.getBytes(StandardCharsets.UTF_8);
    }

    /** A number checked for its type: the value to store (canonical digits) and its keyed hash. */
    public record Prepared(String type, String number, String hash) {
    }

    /** 400 validation-failed on field nationalId when the number is not a valid ID of that type. */
    public Prepared prepare(UUID tenantId, String type, String number) {
        String canonical = EMIRATES_ID.equals(type)
                ? EmiratesIds.normalise(number).orElseThrow(NationalIdSupport::invalid) : number;
        return new Prepared(type, canonical, EMIRATES_ID.equals(type) ? hash(tenantId, type, canonical) : null);
    }

    public static ApiException invalid() {
        String msg = "is not a valid Emirates ID (784-YYYY-NNNNNNN-C with a correct check digit)";
        return new ApiException(HttpStatus.BAD_REQUEST, "invalid-id", "Invalid ID", "nationalId " + msg + ".",
                Map.of("code", "INVALID_ID", "errors", List.of(Map.of("field", "nationalId", "message", msg))));
    }

    /** The signed card data must verify and carry exactly this number; otherwise 400 INVALID_ID (the card is not trusted to fill the form). */
    public void requireCardMatches(String payload, String signature, String normalised) {
        boolean ok = cardSignatureValid(payload, signature);
        if (ok) {
            try {
                JsonNode n = JSON.readTree(payload).path("idNumber");
                ok = n.isTextual() && EmiratesIds.normalise(n.asText()).filter(normalised::equals).isPresent();
            } catch (JsonProcessingException e) {
                ok = false;
            }
        }
        if (!ok) {
            String msg = "card data could not be verified";
            throw new ApiException(HttpStatus.BAD_REQUEST, "invalid-id", "Invalid ID", "cardData: " + msg + ".",
                    Map.of("code", "INVALID_ID", "errors", List.of(Map.of("field", "cardData", "message", msg))));
        }
    }

    /** The other active patient of this clinic holding the same hashed number, if any. */
    @Transactional(readOnly = true)
    public Optional<UUID> duplicateOf(UUID tenantId, String hash, UUID exceptPatientId) {
        return jdbc.query("SELECT id FROM patients WHERE tenant_id = ? AND national_id_hash = ? AND status = 'active' AND id <> ? LIMIT 1",
                (rs, i) -> rs.getObject(1, UUID.class), tenantId, hash, exceptPatientId == null ? new UUID(0, 0) : exceptPatientId)
                .stream().findFirst();
    }

    /** Signed card data from the desk bridge: hex HMAC-SHA256 of the payload. The signing scheme is a pending decision (DECISIONS). */
    public boolean cardSignatureValid(String payload, String signatureHex) {
        if (bridgeKey.length == 0 || signatureHex == null) {
            return false;
        }
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(bridgeKey, "HmacSHA256"));
            byte[] expected = mac.doFinal(payload.getBytes(StandardCharsets.UTF_8));
            return MessageDigest.isEqual(expected, HexFormat.of().parseHex(signatureHex.strip().toLowerCase()));
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            return false;
        }
    }

    private String hash(UUID tenantId, String type, String number) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            if (hashKey.length == 0) { // fail closed: no unkeyed hash of an ID that is brute-forceable
                throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "identifier-key-not-configured", "Identifier key missing", "National ID checks are not configured.");
            }
            mac.init(new SecretKeySpec(hashKey, "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal((tenantId + "|" + type + "|" + number).getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 unavailable", e);
        }
    }
}
