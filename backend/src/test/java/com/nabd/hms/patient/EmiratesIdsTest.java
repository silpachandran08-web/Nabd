package com.nabd.hms.patient;

import com.nabd.hms.common.ApiException;
import org.junit.jupiter.api.Test;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** ACC-036: checksum rules, and the bridge contract with a recorded card (payload + HMAC signature). */
class EmiratesIdsTest {

    @Test
    void checksumAndShape() {
        assertThat(EmiratesIds.normalise("784-1990-1234567-6")).contains("784199012345676");
        assertThat(EmiratesIds.normalise(" 784199012345676 ")).contains("784199012345676");
        assertThat(EmiratesIds.normalise("784-1990-1234567-5")).isEmpty(); // wrong check digit
        assertThat(EmiratesIds.normalise("785-1990-1234567-6")).isEmpty(); // not 784
        assertThat(EmiratesIds.normalise("78419901234567")).isEmpty();     // 14 digits
        assertThat(EmiratesIds.normalise("784-1990-123456A-6")).isEmpty();
        assertThat(EmiratesIds.normalise(null)).isEmpty();
        for (int c = 0; c < 10; c++) { // exactly one check digit is right for a given prefix
            assertThat(EmiratesIds.normalise("78419901234567" + c).isPresent()).isEqualTo(c == 6);
        }
    }

    // recorded card: what the desk bridge returns (fixture values, not a real person)
    private static final String PAYLOAD = "{\"idNumber\":\"784-1990-1234567-6\",\"nameEn\":\"Sample Person\",\"nameAr\":\"شخص تجريبي\","
            + "\"dob\":\"1990-05-01\",\"sex\":\"F\",\"nationality\":\"ARE\"}";

    private static String sign(String key, String payload) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return HexFormat.of().formatHex(mac.doFinal(payload.getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void bridgeContract_signedCardMustVerifyAndCarryTheTypedNumber() throws Exception {
        NationalIdSupport s = new NationalIdSupport(null, "hash-key", "bridge-key");
        String sig = sign("bridge-key", PAYLOAD);
        s.requireCardMatches(PAYLOAD, sig, "784199012345676"); // verifies

        assertThatThrownBy(() -> s.requireCardMatches(PAYLOAD, sign("other-key", PAYLOAD), "784199012345676")).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> s.requireCardMatches(PAYLOAD.replace("Sample", "Forged"), sig, "784199012345676")).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> s.requireCardMatches(PAYLOAD, sig, "784199012345678")).isInstanceOf(ApiException.class); // card for a different number
        assertThatThrownBy(() -> new NationalIdSupport(null, "k", "").requireCardMatches(PAYLOAD, sig, "784199012345676")).isInstanceOf(ApiException.class); // no key configured: untrusted
    }

    @Test
    void hashIsKeyedAndPerTenant_andNeverTheNumber() {
        NationalIdSupport s = new NationalIdSupport(null, "hash-key", "");
        UUID a = UUID.randomUUID();
        String h = s.prepare(a, "emirates_id", "784-1990-1234567-6").hash();
        assertThat(h).matches("[0-9a-f]{64}").isEqualTo(s.prepare(a, "emirates_id", "784199012345676").hash());
        assertThat(h).isNotEqualTo(s.prepare(UUID.randomUUID(), "emirates_id", "784199012345676").hash());
        assertThat(h).isNotEqualTo(new NationalIdSupport(null, "other", "").prepare(a, "emirates_id", "784199012345676").hash());
    }

    @Test
    void aMissingHashKeyFailsClosed() { // Opus M1: no unkeyed fallback
        NationalIdSupport s = new NationalIdSupport(null, "", "");
        assertThatThrownBy(() -> s.prepare(java.util.UUID.randomUUID(), "emirates_id", "784199012345676")).isInstanceOf(ApiException.class);
    }
}
