package com.nabd.hms.clinical;

import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CLN-009: the server side of the one-handed phone consult. A retried autosave (note or Rx draft) after a dropped connection
 * runs once when it carries the same Idempotency-Key (AC4), complaint and diagnosis chips are plain structured text in the SOAP
 * fields (AC5), and a severe allergy cannot be signed by tapping sign alone: it needs a named reason, enforced here and not in
 * the UI (AC3). Drug names and allergies are synthetic test data.
 */
@SuppressWarnings({"unchecked", "rawtypes"})
class Cln009PhoneConsultApiTest extends ApiTestBase {

    @Override
    protected SeededStaff seedStaff(SeededTenant tenant, UUID roleId, String email, String mobilePhone, boolean mfaEnabled,
                                    boolean emailVerified, boolean mobileVerified) {
        return com.nabd.hms.support.ClinicianFixture.licensed(
                super.seedStaff(tenant, roleId, email, mobilePhone, mfaEnabled, emailVerified, mobileVerified));
    }

    private String patient(String token, String name, String phone) {
        return (String) exchange("/v1/patients", HttpMethod.POST, authedJsonBody(token, Map.of(
                "name", name, "phone", phone, "dob", "1990-01-01", "gender", "male")), Map.class).getBody().get("id");
    }

    private String checkIn(String token, String patientId, UUID doctorId) {
        return (String) exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(token, Map.of(
                "patientId", patientId, "doctorId", doctorId.toString())), Map.class).getBody().get("id");
    }

    private ResponseEntity<Map> keyedPatch(String token, String url, String key, Object body) {
        return exchange(url, HttpMethod.PATCH, authedJsonBodyWithHeader(token, "Idempotency-Key", key, body), Map.class);
    }

    @Test
    void aRetriedRxDraftSaveWithTheSameKeyRunsOnceAndLeavesNoDuplicateLine() {
        SeededTenant tenant = seedTenant();
        SeededStaff doc = seedStaff(tenant, seedFullAccessRole(tenant.id()), "c09a@a.com", "+919800090001", false);
        String token = loginAndGetAccessToken(doc);
        String entry = checkIn(token, patient(token, "P09a", "+919999090001"), doc.id());
        String url = "/v1/clinical/prescriptions/" + entry;
        Map<String, Object> body = Map.of("items", List.of(Map.of("drugName", "Cetirizine", "dosage", "10mg", "frequency", "1-0-1", "duration", "5 days")));
        String key = UUID.randomUUID().toString();

        ResponseEntity<Map> first = keyedPatch(token, url, key, body);
        ResponseEntity<Map> retry = keyedPatch(token, url, key, body); // the connection dropped before the reply: same intent, same key
        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(retry.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(first.getHeaders().getFirst("Idempotent-Replayed")).isNull();
        assertThat(retry.getHeaders().getFirst("Idempotent-Replayed")).isNotNull();

        List<Map> items = (List<Map>) exchange(url, HttpMethod.GET, authed(token), Map.class).getBody().get("items");
        assertThat(items).hasSize(1);

        // A later edit is a new intent with a new key and still saves.
        Map<String, Object> edited = Map.of("items", List.of(Map.of("drugName", "Cetirizine", "dosage", "10mg", "frequency", "1-1-1", "duration", "6 days")));
        ResponseEntity<Map> next = keyedPatch(token, url, UUID.randomUUID().toString(), edited);
        assertThat(next.getHeaders().getFirst("Idempotent-Replayed")).isNull();
        assertThat(((List<Map>) exchange(url, HttpMethod.GET, authed(token), Map.class).getBody().get("items")).get(0).get("duration")).isEqualTo("6 days");
    }

    @Test
    void aRetriedNoteAutosaveRunsOnceAndComplaintAndDiagnosisChipsAreStoredAsStructuredText() {
        SeededTenant tenant = seedTenant();
        SeededStaff doc = seedStaff(tenant, seedFullAccessRole(tenant.id()), "c09b@a.com", "+919800090002", false);
        String token = loginAndGetAccessToken(doc);
        String entry = checkIn(token, patient(token, "P09b", "+919999090002"), doc.id());
        String url = "/v1/clinical/notes/" + entry;
        // The chips write plain text into the SOAP fields: complaint phrases joined into Subjective, the diagnosis text (with its ICD-10 code when one is chosen).
        Map<String, Object> body = Map.of("subjective", "Fever; Cough", "plan", "Rest", "diagnosis", "Viral fever (A99)");
        String key = UUID.randomUUID().toString();

        ResponseEntity<Map> first = keyedPatch(token, url, key, body);
        ResponseEntity<Map> retry = keyedPatch(token, url, key, body);
        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(retry.getHeaders().getFirst("Idempotent-Replayed")).isNotNull();
        assertThat(retry.getBody().get("id")).isEqualTo(first.getBody().get("id"));

        Map note = exchange(url, HttpMethod.GET, authed(token), Map.class).getBody();
        assertThat(note.get("subjective")).isEqualTo("Fever; Cough");
        assertThat(note.get("diagnosis")).isEqualTo("Viral fever (A99)");
    }

    @Test
    void tappingSignOnASevereAllergyLineStaysBlockedServerSideUntilANamedReasonIsRecorded() {
        SeededTenant tenant = seedTenant();
        SeededStaff doc = seedStaff(tenant, seedFullAccessRole(tenant.id()), "c09c@a.com", "+919800090003", false);
        String token = loginAndGetAccessToken(doc);
        String patientId = patient(token, "P09c", "+919999090003");
        exchange("/v1/clinical/patients/" + patientId + "/allergies", HttpMethod.POST,
                authedJsonBody(token, Map.of("substance", "Penicillin", "severity", "severe", "reaction", "anaphylaxis")), Map.class);
        String entry = checkIn(token, patientId, doc.id());
        String url = "/v1/clinical/prescriptions/" + entry;
        Map<String, Object> line = Map.of("drugName", "Amoxicillin-Penicillin combo", "dosage", "250mg");
        assertThat(exchange(url, HttpMethod.PATCH, authedJsonBody(token, Map.of("items", List.of(line))), Map.class).getBody().get("unresolvedWarnings")).isEqualTo(1);

        // Tap sign twice (the second tap re-opens the sheet in the UI): both are refused, nothing is signed.
        for (int tap = 0; tap < 2; tap++) {
            ResponseEntity<Map> refused = exchange(url + "/sign", HttpMethod.POST, authed(token), Map.class);
            assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
            assertThat(refused.getBody().get("type")).asString().contains("warning-unresolved");
        }
        // Not a named reason: refused. A named one: recorded, then signing succeeds.
        ResponseEntity<Map> free = exchange(url, HttpMethod.PATCH, authedJsonBody(token, Map.of("items", List.of(Map.of("drugName", "Amoxicillin-Penicillin combo",
                "dosage", "250mg", "overrides", List.of(Map.of("kind", "allergy", "reasonCode", "because")))))), Map.class);
        assertThat(free.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(exchange(url + "/sign", HttpMethod.POST, authed(token), Map.class).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        exchange(url, HttpMethod.PATCH, authedJsonBody(token, Map.of("items", List.of(Map.of("drugName", "Amoxicillin-Penicillin combo",
                "dosage", "250mg", "overrides", List.of(Map.of("kind", "allergy", "reasonCode", "direct_supervision")))))), Map.class);
        assertThat(exchange(url + "/sign", HttpMethod.POST, authed(token), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
    }
}
