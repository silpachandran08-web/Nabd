package com.nabd.hms.patient;

import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** ACC-036: Emirates ID check endpoint, duplicate warning, and storage (sealed number, hash only in the indexed column). */
class Acc036EmiratesIdApiTest extends ApiTestBase {

    private static final String EID = "784-1990-1234567-6";
    private static final String EID_DIGITS = "784199012345676";

    private String desk(SeededTenant t) {
        UUID role = seedRole(t.id(), "Receptionist", false, new ModuleGrant("patients", true, true, false, false, false, false, false));
        return loginAndGetAccessToken(seedStaff(t, role, "acc036-" + UUID.randomUUID() + "@a.com", "+9198" + (10000000 + (int) (Math.random() * 89999999)), false));
    }

    private ResponseEntity<Map> verify(String token, String number) {
        return exchange("/v1/patients/id-documents/verify", HttpMethod.POST,
                authedJsonBody(token, Map.of("type", "emirates_id", "number", number)), Map.class);
    }

    private ResponseEntity<Map> register(String token, String nationalId) {
        Map<String, Object> body = new HashMap<>(Map.of("name", "Eid " + UUID.randomUUID().toString().substring(0, 8),
                "mobile", "+9198" + (10000000 + (int) (Math.random() * 89999999)), "dob", "1985-03-02", "gender", "male",
                "nationalId", nationalId, "nationalIdType", "emirates_id"));
        return exchange("/v1/patients", HttpMethod.POST, authedJsonBody(token, body), Map.class);
    }

    @Test
    void validNumberIsNormalised_andAWrongChecksumIsAFieldError() {
        String token = desk(seedTenant());
        ResponseEntity<Map> ok = verify(token, EID);
        assertThat(ok.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(ok.getBody()).containsEntry("valid", true).containsEntry("normalised", EID_DIGITS).containsEntry("duplicateOf", null);

        ResponseEntity<Map> bad = verify(token, "784-1990-1234567-5");
        assertThat(bad.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(bad.getBody().get("code")).isEqualTo("INVALID_ID");
        assertThat(((List<Map<String, String>>) bad.getBody().get("errors")).get(0)).containsEntry("field", "nationalId");
        assertThat(register(token, "784-1990-1234567-5").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST); // saving is gated the same way
        assertThat(verify(token, "12345").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void anIdOnAnotherPatientShowsADuplicate_andStorageIsSealedWithOnlyTheHashIndexed() {
        SeededTenant t = seedTenant();
        String token = desk(t);
        ResponseEntity<Map> first = register(token, EID);
        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        UUID id = UUID.fromString((String) first.getBody().get("id"));

        assertThat(verify(token, EID_DIGITS).getBody()).containsEntry("duplicateOf", id.toString());

        Map<String, Object> row = inTenantTx(t.id(), () -> jdbc.queryForMap(
                "SELECT national_id_enc, national_id_type, national_id_hash FROM patients WHERE id = ?", id));
        assertThat(row.get("national_id_type")).isEqualTo("emirates_id");
        String hash = (String) row.get("national_id_hash");
        assertThat(hash).matches("[0-9a-f]{64}").doesNotContain(EID_DIGITS);
        assertThat(new String((byte[]) row.get("national_id_enc"), java.nio.charset.StandardCharsets.ISO_8859_1)).doesNotContain(EID_DIGITS);
        String audit = inTenantTx(t.id(), () -> jdbc.queryForObject(
                "SELECT string_agg(after::text, ' ') FROM audit_log WHERE action = 'patient.id_document.verified'", String.class));
        assertThat(audit).doesNotContain(EID_DIGITS);

        // another clinic sees no duplicate (hash is per tenant, RLS on patients)
        assertThat(verify(desk(seedTenant()), EID).getBody()).containsEntry("duplicateOf", null);
    }
}
