package com.nabd.hms.messaging;

import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.support.S16E16FakeServicesBase;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** QA-A (wave 11) COM-033 against Core with the fake Comms: M-01..M-07 of auto-w11-qa-a-testcases.md. */
@SuppressWarnings({"unchecked", "rawtypes"})
class AutoW11QaACom033Test extends S16E16FakeServicesBase {

    private record Setup(SeededTenant tenant, String editor, String viewer, String noInbox, String patientId, String visitId) {
    }

    private Setup setup(String tag, String phone) {
        SeededTenant t = seedTenant();
        SeededStaff e = seedStaff(t, seedRole(t.id(), "MediaEditorQ", false, new ModuleGrant("inbox", true, false, true, false, false, false, false), fullGrant("patients"), fullGrant("queue"), fullGrant("clinical")), "e" + tag + t.slug() + "@a.com", phone, false);
        SeededStaff v = seedStaff(t, seedRole(t.id(), "InboxViewQ", false, new ModuleGrant("inbox", true, false, false, false, false, false, false)), "v" + tag + t.slug() + "@a.com", phone.replace("+9198", "+9197"), false);
        SeededStaff n = seedStaff(t, seedRole(t.id(), "NoInboxQ", false, fullGrant("patients")), "n" + tag + t.slug() + "@a.com", phone.replace("+9198", "+9196"), false);
        String editor = loginAndGetAccessToken(e);
        String patient = (String) exchange("/v1/patients", HttpMethod.POST, authedJsonBody(editor, Map.of("name", "Media Patient", "phone", phone.replace("+9198", "+9199"), "dob", "1990-01-01", "gender", "male")), Map.class).getBody().get("id");
        mediaPatient = UUID.fromString(patient);
        mediaAttachedEncounter = null;
        mediaAttachedDocument = null;
        mediaStatus = "clean";
        String visit = (String) exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(editor, Map.of("patientId", patient, "doctorId", e.id().toString())), Map.class).getBody().get("id");
        return new Setup(t, editor, loginAndGetAccessToken(v), loginAndGetAccessToken(n), patient, visit);
    }

    private ResponseEntity<Map> attach(String token, UUID message, Object body) {
        HttpHeaders h = new HttpHeaders();
        h.putAll(authedJsonBody(token, Map.of()).getHeaders());
        h.set("Idempotency-Key", UUID.randomUUID().toString());
        return exchange("/v1/inbox/messages/" + message + "/attach-to-visit", HttpMethod.POST, new HttpEntity<>(body, h), Map.class);
    }

    @Test
    void m01_m02_m05_happyBadBodyAndReplay() {
        Setup s = setup("a", "+919800440001");
        UUID message = UUID.randomUUID();
        ResponseEntity<Map> r = attach(s.editor(), message, Map.of("encounterId", s.visitId()));
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        Map<?, ?> item = (Map<?, ?>) ((List<?>) exchange("/v1/clinical/visits/" + s.visitId() + "/attachments", HttpMethod.GET, authed(s.editor()), Map.class).getBody().get("items")).get(0);
        assertThat(item.get("kind")).isEqualTo("patient_media");
        assertThat(item.get("receivedAt")).isNotNull();
        // M-02: no visit chosen (empty object, null id, malformed uuid) is a 400, never a 500
        mediaAttachedEncounter = null;
        assertThat(attach(s.editor(), message, Map.of()).getStatusCode().value()).as("empty body").isEqualTo(400);
        assertThat(attach(s.editor(), message, "{\"encounterId\":\"not-a-uuid\"}").getStatusCode().value()).as("bad uuid").isEqualTo(400);
        // M-05: comms says it already attached this visit: the same document is returned, nothing is filed twice
        UUID doc = UUID.fromString((String) r.getBody().get("documentId"));
        mediaAttachedEncounter = UUID.fromString(s.visitId());
        mediaAttachedDocument = doc;
        ResponseEntity<Map> again = attach(s.editor(), message, Map.of("encounterId", s.visitId()));
        assertThat(again.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(again.getBody().get("documentId")).isEqualTo(doc.toString());
        assertThat((List<?>) exchange("/v1/clinical/visits/" + s.visitId() + "/attachments", HttpMethod.GET, authed(s.editor()), Map.class).getBody().get("items")).hasSize(1);
    }

    @Test
    void m03_permissions() {
        Setup s = setup("b", "+919800440002");
        UUID message = UUID.randomUUID();
        assertThat(attach(s.viewer(), message, Map.of("encounterId", s.visitId())).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(attach(s.noInbox(), message, Map.of("encounterId", s.visitId())).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/inbox/messages/" + message + "/media", HttpMethod.GET, authed(s.noInbox()), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/inbox/messages/" + message + "/attach-to-visit", HttpMethod.POST, new HttpEntity<>(Map.of("encounterId", s.visitId())), Map.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat((List<?>) exchange("/v1/clinical/visits/" + s.visitId() + "/attachments", HttpMethod.GET, authed(s.editor()), Map.class).getBody().get("items")).isEmpty();
    }

    @Test
    void m04_unavailableStatesRefuseAndAttachNothing() {
        Setup s = setup("c", "+919800440003");
        for (String status : List.of("pending", "failed", "infected", "unavailable")) {
            mediaStatus = status;
            ResponseEntity<Map> r = attach(s.editor(), UUID.randomUUID(), Map.of("encounterId", s.visitId()));
            assertThat(r.getStatusCode()).as(status).isEqualTo(HttpStatus.CONFLICT);
            assertThat(String.valueOf(r.getBody())).contains("inbox-media-unavailable");
        }
        mediaStatus = "clean";
        mediaPatient = UUID.randomUUID(); // a thread linked to someone else (the fake cannot emit a JSON null patientRef)
        assertThat(attach(s.editor(), UUID.randomUUID(), Map.of("encounterId", s.visitId())).getStatusCode()).as("other patient").isEqualTo(HttpStatus.CONFLICT);
        assertThat((List<?>) exchange("/v1/clinical/visits/" + s.visitId() + "/attachments", HttpMethod.GET, authed(s.editor()), Map.class).getBody().get("items")).isEmpty();
    }

    @Test
    void m06_aVisitOfAnotherTenantIsNotFound() {
        Setup a = setup("d", "+919800440004");
        Setup b = setup("e", "+919800440005");
        mediaPatient = UUID.fromString(a.patientId());
        ResponseEntity<Map> r = attach(b.editor(), UUID.randomUUID(), Map.of("encounterId", a.visitId()));
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat((List<?>) exchange("/v1/clinical/visits/" + a.visitId() + "/attachments", HttpMethod.GET, authed(a.editor()), Map.class).getBody().get("items")).isEmpty();
    }
}
