package com.nabd.hms.identity.link;

import com.nabd.hms.common.ApiException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Base64;
import java.util.HexFormat;
import java.util.UUID;

/**
 * IDC-033: the regional link key's uses, each under its own domain tag so one key never produces a value valid for another purpose:
 * blind indexes of the mobile, date of birth and ABHA number (equal inputs collide, nothing is readable), the pairwise person
 * reference (differs per clinic) and the OTP hash. The key comes from the region's secret store (app.identity.link-key), not from code.
 */
@Component
public class LinkKeys {

    private final byte[] key;

    LinkKeys(@Value("${app.identity.link-key:${app.identity.blind-index-key:${app.crypto.key:}}}") String key) {
        this.key = key == null || key.isBlank() ? new byte[0] : key.getBytes(StandardCharsets.UTF_8);
    }

    /** Hex HMAC over region|domain|value. */
    public String blind(String domain, String region, String value) {
        return HexFormat.of().formatHex(mac(domain + "|" + region + "|" + value));
    }

    /** base64url(HMAC-SHA256(region_link_key, person_id || tenant_id)): 43 characters, different for every clinic. */
    String personRef(UUID personId, UUID tenantId) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(mac("PERSON_REF|" + personId + "|" + tenantId));
    }

    String otpHash(String challengeId, String code) {
        return HexFormat.of().formatHex(mac("LINK_OTP|" + challengeId + "|" + code));
    }

    private byte[] mac(String input) {
        if (key.length == 0) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "identifier-key-not-configured", "Identifier key missing", "Identity linking is not configured.");
        }
        try {
            Mac m = Mac.getInstance("HmacSHA256");
            m.init(new SecretKeySpec(key, "HmacSHA256"));
            return m.doFinal(input.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
