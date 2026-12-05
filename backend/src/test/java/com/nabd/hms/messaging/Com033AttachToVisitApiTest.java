package com.nabd.hms.messaging;

import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.support.S16E16FakeServicesBase;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** COM-033: "Attach to visit" files the patient's WhatsApp media on a visit; the consult lists it; wrong patient, wrong permission and unavailable media are refused. */
class Com033AttachToVisitApiTest extends S16E16FakeServicesBase {

    private record Setup(SeededTenant tenant, String editor, String viewer, String patientId, String visitId) {
    }

    private String registerPatient(String token, String phone) {
        ResponseEntity<Map> r = exchange("/v1/patients", HttpMethod.POST, authedJsonBody(token, Map.of("name", "Media Patient", "phone", phone, "dob", "1990-01-01", "gender", "male")), Map.class);
        assertThat(r.getStatusCode().value()).as("register: %s", r.getBody()).isEqualTo(201);
        return (String) r.getBody().get("id");
    }

    private String checkIn(String token, String patientId, UUID doctorId) {
        return (String) exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(token, Map.of("patientId", patientId, "doctorId", doctorId.toString())), Map.class).getBody().get("id");
    }

    private Setup setup(String tag, String phone) {
        SeededTenant t = seedTenant();
        SeededStaff e = seedStaff(t, seedRole(t.id(), "MediaEditor", false, new ModuleGrant("inbox", true, false, true, false, false, false, false), fullGrant("patients"), fullGrant("queue"), fullGrant("clinical")), "e" + tag + t.slug() + "@a.com", phone, false);
        UUID viewRole = seedRole(t.id(), "InboxView", false, new ModuleGrant("inbox", true, false, false, false, false, false, false));
        SeededStaff v = seedStaff(t, viewRole, "v" + tag + t.slug() + "@a.com", phone.replace("+9198", "+9197"), false);
        String editor = loginAndGetAccessToken(e);
        String patient = registerPatient(editor, phone.replace("+9198", "+9199"));
        mediaPatient = UUID.fromString(patient);
        mediaAttachedEncounter = null;
        mediaAttachedDocument = null;
        mediaStatus = "clean";
        return new Setup(t, editor, loginAndGetAccessToken(v), patient, checkIn(editor, patient, e.id()));
    }

    private ResponseEntity<Map> attach(String token, UUID message, String visitId) {
        org.springframework.http.HttpHeaders h = new org.springframework.http.HttpHeaders();
        h.putAll(authedJsonBody(token, Map.of()).getHeaders());
        h.set("Idempotency-Key", UUID.randomUUID().toString());
        return exchange("/v1/inbox/messages/" + message + "/attach-to-visit", HttpMethod.POST, new org.springframework.http.HttpEntity<>(Map.of("encounterId", visitId), h), Map.class);
    }

    @Test
    void attachedMediaIsListedInTheConsultWithTheTimeReceivedAndTheActionIsAudited() {
        Setup s = setup("a", "+919800330001");
        UUID message = UUID.randomUUID();
        INBOX_SEEN.clear();
        ResponseEntity<Map> r = attach(s.editor(), message, s.visitId());
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        String documentId = (String) r.getBody().get("documentId");
        assertThat(INBOX_SEEN).anyMatch(x -> x.startsWith("POST") && x.contains("/messages/" + message + "/media/attached") && x.contains(s.visitId()) && x.contains(documentId));
        ResponseEntity<Map> list = exchange("/v1/clinical/visits/" + s.visitId() + "/attachments", HttpMethod.GET, authed(s.editor()), Map.class);
        Map<?, ?> item = (Map<?, ?>) ((List<?>) list.getBody().get("items")).get(0);
        assertThat(item.get("attachmentId")).isEqualTo(documentId);
        assertThat(item.get("kind")).isEqualTo("patient_media");
        assertThat(item.get("contentType")).isEqualTo("audio/ogg");
        assertThat(String.valueOf(item.get("receivedAt"))).startsWith("2026-11-02T09:59");
        JdbcTemplate su = new JdbcTemplate(superuserDataSource());
        assertThat(su.queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'inbox.media.attach'", Integer.class, s.tenant().id())).isEqualTo(1);
        assertThat(su.queryForObject("SELECT purpose FROM file_objects WHERE tenant_id = ? AND id = (SELECT file_id FROM visit_attachments WHERE id = ?::uuid)", String.class, s.tenant().id(), documentId))
                .isEqualTo("whatsapp_media");
    }

    @Test
    void aSecondClickOnTheSameVisitReturnsTheFirstDocumentAndAnotherVisitIsRefused() {
        Setup s = setup("b", "+919800330002");
        UUID doc = UUID.randomUUID();
        mediaAttachedEncounter = UUID.fromString(s.visitId());
        mediaAttachedDocument = doc;
        ResponseEntity<Map> again = attach(s.editor(), UUID.randomUUID(), s.visitId());
        assertThat(again.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(again.getBody().get("documentId")).isEqualTo(doc.toString());
        ResponseEntity<Map> other = attach(s.editor(), UUID.randomUUID(), UUID.randomUUID().toString());
        assertThat(other.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(String.valueOf(other.getBody())).contains("inbox-already-attached");
    }

    @Test
    void wrongPatientUnknownVisitUnavailableMediaAndMissingPermissionAreRefused() {
        Setup s = setup("c", "+919800330003");
        mediaPatient = UUID.randomUUID(); // the thread belongs to someone else
        assertThat(attach(s.editor(), UUID.randomUUID(), s.visitId()).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        mediaPatient = UUID.fromString(s.patientId());
        assertThat(attach(s.editor(), UUID.randomUUID(), UUID.randomUUID().toString()).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        mediaStatus = "infected";
        ResponseEntity<Map> bad = attach(s.editor(), UUID.randomUUID(), s.visitId());
        assertThat(bad.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(String.valueOf(bad.getBody())).contains("inbox-media-unavailable");
        mediaStatus = "clean";
        assertThat(attach(s.viewer(), UUID.randomUUID(), s.visitId()).getStatusCode()).as("inbox:view cannot attach").isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/clinical/visits/" + s.visitId() + "/attachments", HttpMethod.GET, authed(s.editor()), Map.class).getBody().get("items")).isEqualTo(List.of());
    }

    @Test
    void theInboxPlayerGetsTheBytesForInboxViewersAndIsPhiLogged() throws Exception {
        Setup s = setup("d", "+919800330004");
        UUID message = UUID.randomUUID();
        ResponseEntity<Map> r = exchange("/v1/inbox/messages/" + message + "/media", HttpMethod.GET, authed(s.viewer()), Map.class);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(r.getBody().get("contentType")).isEqualTo("audio/ogg");
        assertThat(new String(java.util.Base64.getDecoder().decode((String) r.getBody().get("data")))).isEqualTo("OggS-test");
        Thread.sleep(1500); // the PLT-039 writer is asynchronous
        assertThat(new JdbcTemplate(superuserDataSource()).queryForObject("SELECT count(*) FROM phi_read_log WHERE tenant_id = ? AND patient_id = ?::uuid AND resource_type = 'inbox_media'",
                Integer.class, s.tenant().id(), s.patientId())).isEqualTo(1);
        assertThat(exchange("/v1/inbox/messages/" + message + "/media", HttpMethod.GET, null, Map.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }
}
