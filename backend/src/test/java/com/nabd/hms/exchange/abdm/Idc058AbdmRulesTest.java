package com.nabd.hms.exchange.abdm;

import com.nabd.hms.identity.api.AbdmGatewayAuth;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * IDC-058: the rules that need no database: the consent checks (status, expiry, date range, hiTypes), the hiType to category mapping, the Fidelius envelope
 * (round trip, tamper, bad key material) and the push-URL guard. TEST DATA: synthetic.
 */
class Idc058AbdmRulesTest {

    private static final Instant NOW = Instant.parse("2026-12-07T10:00:00Z");
    private static final AbdmScope SCOPE = new AbdmScope(List.of("Prescription"), Instant.parse("2026-01-01T00:00:00Z"), Instant.parse("2026-06-30T00:00:00Z"),
            Instant.parse("2027-01-01T00:00:00Z"), "hiu-1", List.of("c1"));

    private static String refusal(String status, Instant validUntil, AbdmScope sc, String from, String to) {
        return AbdmHipService.refusal(status, validUntil, sc, from == null ? null : Instant.parse(from), to == null ? null : Instant.parse(to), NOW).orElse("");
    }

    @Test
    void aRequestInsideTheGrantedRangeOfAnOpenUnexpiredConsentIsFine() {
        for (String status : List.of("PATIENT_APPROVED", "DOCTOR_APPROVED", "ACTIVE")) {
            assertThat(refusal(status, Instant.parse("2027-01-01T00:00:00Z"), SCOPE, "2026-01-01T00:00:00Z", "2026-06-30T00:00:00Z")).isEmpty();
        }
    }

    @Test
    void everyWayOutsideTheConsentIsRefused() {
        Instant later = Instant.parse("2027-01-01T00:00:00Z");
        for (String status : List.of("REQUESTED", "REVOKED", "EXPIRED", "DENIED", "CANCELLED", "")) {
            assertThat(refusal(status, later, SCOPE, "2026-02-01T00:00:00Z", "2026-03-01T00:00:00Z")).isEqualTo("consent-not-active");
        }
        // either expiry is enough: the mirror's own validity (clamped by the cap) or ABDM's
        assertThat(refusal("ACTIVE", NOW, SCOPE, "2026-02-01T00:00:00Z", "2026-03-01T00:00:00Z")).isEqualTo("consent-expired");
        assertThat(refusal("ACTIVE", later, new AbdmScope(SCOPE.hiTypes(), SCOPE.from(), SCOPE.to(), NOW, "hiu-1", SCOPE.careContexts()), "2026-02-01T00:00:00Z", "2026-03-01T00:00:00Z"))
                .isEqualTo("consent-expired");
        // the range is never widened by one second at either end, and must be a real range
        assertThat(refusal("ACTIVE", later, SCOPE, "2025-12-31T23:59:59Z", "2026-03-01T00:00:00Z")).isEqualTo("outside-consent-range");
        assertThat(refusal("ACTIVE", later, SCOPE, "2026-02-01T00:00:00Z", "2026-06-30T00:00:01Z")).isEqualTo("outside-consent-range");
        assertThat(refusal("ACTIVE", later, SCOPE, "2026-03-01T00:00:00Z", "2026-03-01T00:00:00Z")).isEqualTo("outside-consent-range");
        assertThat(refusal("ACTIVE", later, SCOPE, null, "2026-03-01T00:00:00Z")).isEqualTo("outside-consent-range");
        // nothing granted to serve
        assertThat(refusal("ACTIVE", later, new AbdmScope(List.of(), SCOPE.from(), SCOPE.to(), SCOPE.expiry(), "hiu-1", List.of("c1")), "2026-02-01T00:00:00Z", "2026-03-01T00:00:00Z")).isEqualTo("no-scope");
        assertThat(refusal("ACTIVE", later, new AbdmScope(List.of("Prescription"), SCOPE.from(), SCOPE.to(), SCOPE.expiry(), "hiu-1", List.of()), "2026-02-01T00:00:00Z", "2026-03-01T00:00:00Z")).isEqualTo("no-scope");
    }

    @Test
    void onlyHiTypesWithAnExactCategoryAreServed() {
        assertThat(AbdmScope.categories(Set.of("Prescription", "DiagnosticReport", "OPConsultation", "WellnessRecord", "HealthDocumentRecord")))
                .containsExactly("documents", "labs", "notes", "prescriptions", "vitals");
        // a prescription grant is only prescriptions: never notes, labs or a sensitivity label
        assertThat(AbdmScope.categories(Set.of("Prescription"))).containsExactly("prescriptions");
        // these are not served at all (the adapter cannot cut them exactly): never mapped to a wider category
        assertThat(AbdmScope.CATEGORY).doesNotContainKeys("DischargeSummary", "ImmunizationRecord");
        assertThat(AbdmScope.CATEGORY.values()).doesNotContain("mental_health", "hiv_sti", "reproductive", "substance_use", "genetic", "sexual_violence");
    }

    @Test
    void theScopeSurvivesStorageUnchanged() {
        AbdmScope back = AbdmScope.fromJson(SCOPE.toJson());
        assertThat(back).isEqualTo(SCOPE);
    }

    @Test
    void aTimeWithoutAZoneIsNeverGuessed() {
        assertThat(AbdmHipService.time("2026-01-01T00:00:00Z")).isEqualTo(Instant.parse("2026-01-01T00:00:00Z"));
        assertThat(AbdmHipService.time("2026-01-01T05:30:00+05:30")).isEqualTo(Instant.parse("2026-01-01T00:00:00Z"));
        assertThat(AbdmHipService.time("2026-01-01T00:00:00")).isNull();
        assertThat(AbdmHipService.time("tomorrow")).isNull();
        assertThat(AbdmHipService.time(null)).isNull();
    }

    @Test
    void fideliusRoundTripsAndRefusesTamperingAndBadKeys() throws Exception {
        KeyPair receiver = KeyPairGenerator.getInstance("X25519").generateKeyPair();
        byte[] nonce = new byte[32];
        new java.security.SecureRandom().nextBytes(nonce);
        String pub = Base64.getEncoder().encodeToString(FideliusCrypto.rawPublic(receiver));
        byte[] plain = "{\"resourceType\":\"Bundle\"}".getBytes();

        FideliusCrypto.Encrypted e = new FideliusCrypto(pub, Base64.getEncoder().encodeToString(nonce)).encrypt(plain);
        assertThat(FideliusCrypto.decrypt(receiver, nonce, e.senderPublicKey(), e.senderNonce(), e.content())).isEqualTo(plain);
        assertThat(e.content()).doesNotContain("Bundle");
        // a fresh key and nonce every time: two pushes of the same bytes never look alike
        FideliusCrypto.Encrypted again = new FideliusCrypto(pub, Base64.getEncoder().encodeToString(nonce)).encrypt(plain);
        assertThat(again.content()).isNotEqualTo(e.content());
        assertThat(again.senderPublicKey()).isNotEqualTo(e.senderPublicKey());
        // M1: two entries never share a sender nonce, and one instance encrypts only once (no GCM key/IV reuse)
        assertThat(again.senderNonce()).isNotEqualTo(e.senderNonce());
        FideliusCrypto once = new FideliusCrypto(pub, Base64.getEncoder().encodeToString(nonce));
        once.encrypt(plain);
        assertThatThrownBy(() -> once.encrypt(plain)).isInstanceOf(IllegalStateException.class);
        // the X.509 form of the HIU key is accepted too
        byte[] spki = new byte[44];
        System.arraycopy(new byte[]{0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x6e, 0x03, 0x21, 0x00}, 0, spki, 0, 12);
        System.arraycopy(FideliusCrypto.rawPublic(receiver), 0, spki, 12, 32);
        FideliusCrypto.Encrypted viaSpki = new FideliusCrypto(Base64.getEncoder().encodeToString(spki), Base64.getEncoder().encodeToString(nonce)).encrypt(plain);
        assertThat(FideliusCrypto.decrypt(receiver, nonce, viaSpki.senderPublicKey(), viaSpki.senderNonce(), viaSpki.content())).isEqualTo(plain);
        // one flipped bit fails the GCM tag
        byte[] ct = Base64.getDecoder().decode(e.content());
        ct[0] ^= 1;
        assertThatThrownBy(() -> FideliusCrypto.decrypt(receiver, nonce, e.senderPublicKey(), e.senderNonce(), Base64.getEncoder().encodeToString(ct))).isInstanceOf(java.security.GeneralSecurityException.class);
        // another receiver cannot read it
        KeyPair other = KeyPairGenerator.getInstance("X25519").generateKeyPair();
        assertThatThrownBy(() -> FideliusCrypto.decrypt(other, nonce, e.senderPublicKey(), e.senderNonce(), e.content())).isInstanceOf(java.security.GeneralSecurityException.class);
        // bad key material is refused before anything is encrypted
        String goodNonce = Base64.getEncoder().encodeToString(nonce);
        assertThatThrownBy(() -> new FideliusCrypto("not-base64!!", goodNonce)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new FideliusCrypto(Base64.getEncoder().encodeToString(new byte[31]), goodNonce)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new FideliusCrypto(pub, Base64.getEncoder().encodeToString(new byte[16]))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void theHiuPushUrlMustBeAPublicHttpsHost() {
        HttpHiuDataPush push = new HttpHiuDataPush(Mockito.mock(com.nabd.hms.shared.integration.ResilientHttpClient.class, Mockito.RETURNS_DEEP_STUBS));
        for (String bad : List.of("http://example.org/x", "https://127.0.0.1/x", "https://localhost/x", "https://10.0.0.5/x", "https://192.168.1.1/x", "https://169.254.169.254/latest",
                "https://[::1]/x", "https://user:pw@example.org/x", "https://example.org:8443/x", "ftp://example.org/x", "not a url", "https:///x")) {
            assertThat(push.acceptable(bad)).as(bad).isFalse();
        }
    }

    @Test
    void theCallbackChecksTheGatewaySignatureBeforeAnythingElse() {
        AbdmHipService service = Mockito.mock(AbdmHipService.class);
        AbdmGatewayAuth deny = a -> {
            throw new com.nabd.hms.common.ApiException(org.springframework.http.HttpStatus.UNAUTHORIZED, "unauthorized", "Unauthorized", "no");
        };
        AbdmHipController c = new AbdmHipController(deny, service);
        assertThatThrownBy(() -> c.consentNotify(null, "h", "r", Map.of())).hasMessageContaining("no");
        assertThatThrownBy(() -> c.healthInformationRequest("Bearer x", "h", "r", "u", Map.of())).hasMessageContaining("no");
        Mockito.verifyNoInteractions(service);
        // a request without a facility id is refused after the signature
        AbdmHipController signed = new AbdmHipController(a -> { }, service);
        assertThatThrownBy(() -> signed.healthInformationRequest("Bearer x", null, "r", "u", Map.of())).isInstanceOf(com.nabd.hms.common.ApiException.class);
        Mockito.verifyNoInteractions(service);
    }
}
