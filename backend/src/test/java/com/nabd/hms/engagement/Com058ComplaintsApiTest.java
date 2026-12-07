package com.nabd.hms.engagement;

import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.organization.health.ComplianceHealthService;
import com.nabd.hms.patient.api.PatientRefs;
import com.nabd.hms.support.ApiTestBase;
import com.nabd.hms.support.InternalTestTokens;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtEncoder;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * COM-058: the complaints queue. A chat complaint opens at L1 with a public reference and an acknowledgement requested in the same transaction; an unacknowledged
 * L1 complaint escalates to L2 (then L3) when its deadline passes and the owners are told; a privacy complaint starts at L3; resolving needs a note, tells the
 * patient by reference only, and the timeline shows every step with actor and time; the queue needs inbox:view and its steps inbox:edit; one clinic never sees another's.
 */
@SuppressWarnings({"unchecked", "rawtypes"})
class Com058ComplaintsApiTest extends ApiTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger(5_800_000);
    private final JdbcTemplate su = new JdbcTemplate(superuserDataSource());

    @Autowired JwtEncoder encoder;
    @Autowired PatientRefs refs;
    @Autowired ComplaintSlaJob job;
    @Autowired ComplianceHealthService card;

    private record Clinic(SeededTenant t, String owner, String viewer, String nobody, String edge) {
        UUID id() {
            return t.id();
        }
    }

    private static String phone() {
        return "+9190" + String.format("%08d", SEQ.incrementAndGet());
    }

    private Clinic clinic() {
        SeededTenant t = seedTenant();
        String u = UUID.randomUUID().toString().substring(0, 8);
        SeededStaff owner = seedStaff(t, seedRole(t.id(), "Owner", true, fullGrant("inbox"), fullGrant("compliance"), fullGrant("patients")), "c58-o-" + u + "@a.com", phone(), false);
        SeededStaff viewer = seedStaff(t, seedRole(t.id(), "Viewer " + u, false, new ModuleGrant("inbox", true, false, false, false, false, false, false)), "c58-v-" + u + "@a.com", phone(), false);
        SeededStaff nobody = seedStaff(t, seedRole(t.id(), "Nobody " + u, false, fullGrant("queue")), "c58-n-" + u + "@a.com", phone(), false);
        return new Clinic(t, loginAndGetAccessToken(owner), loginAndGetAccessToken(viewer), loginAndGetAccessToken(nobody), InternalTestTokens.mint(encoder, "patient-access-edge", t.id()));
    }

    private UUID patient(UUID t, String phone, String name) {
        return inTenantTx(t, () -> jdbc.queryForObject("INSERT INTO patients (tenant_id, name, phone, dob, gender) VALUES (?,?,?,'1990-01-01','other') RETURNING id", UUID.class, t, name, phone));
    }

    private void template(UUID t, String name) {
        inTenantTx(t, () -> jdbc.update("""
                INSERT INTO whatsapp_templates (tenant_id, name, meta_name, language, category, header_text, body, param_count, status)
                VALUES (?, ?, ?, 'en', 'UTILITY', 'Complaint', 'Hello {{1}}, {{2}}.', 2, 'approved')
                """, t, name, "m_" + UUID.randomUUID().toString().replace("-", "")));
    }

    private ResponseEntity<Map> chat(Clinic c, String patientRef, String category, String description, String key) {
        Map<String, Object> body = new java.util.HashMap<>(Map.of("patientRef", patientRef, "category", category));
        if (description != null) body.put("description", description);
        return exchange("/internal/v1/tenants/" + c.id() + "/complaints", HttpMethod.POST, authedJsonBodyWithHeader(c.edge(), "Idempotency-Key", key, body), Map.class);
    }

    private ResponseEntity<Map> desk(String token, Map<String, Object> body) {
        return exchange("/v1/complaints", HttpMethod.POST, authedJsonBodyWithHeader(token, "Idempotency-Key", UUID.randomUUID().toString(), body), Map.class);
    }

    private ResponseEntity<Map> step(String token, UUID id, String path, Map<String, Object> body, String key) {
        return exchange("/v1/complaints/" + id + "/" + path, HttpMethod.POST, authedJsonBodyWithHeader(token, "Idempotency-Key", key, body), Map.class);
    }

    private UUID idOf(Clinic c, String ref) {
        return su.queryForObject("SELECT id FROM complaints WHERE tenant_id = ? AND public_ref = ?", UUID.class, c.id(), ref);
    }

    private int count(String sql, Object... args) {
        return su.queryForObject(sql, Integer.class, args);
    }

    private List<String> kinds(UUID id) {
        return su.queryForList("SELECT kind FROM complaint_events WHERE complaint_id = ? ORDER BY id", String.class, id);
    }

    /** A chat complaint of a fresh patient; returns the complaint id. */
    private UUID chatComplaint(Clinic c, String category) {
        String ph = phone();
        UUID p = patient(c.id(), ph, "Asha Rao");
        String ref = inTenantTx(c.id(), () -> refs.refFor(p));
        ResponseEntity<Map> r = chat(c, ref, category, "The doctor was rude to me", UUID.randomUUID().toString());
        assertThat(r.getStatusCode()).as(String.valueOf(r.getBody())).isEqualTo(HttpStatus.CREATED);
        return idOf(c, (String) r.getBody().get("complaintRef"));
    }

    @Test
    void deskComplaintOpensAtL1WithAReferenceADayToAcknowledgeAndOneEventWithoutText() {
        Clinic c = clinic();
        ResponseEntity<Map> r = desk(c.owner(), Map.of("category", "billing", "channel", "phone", "description", "Charged twice for the same visit"));
        assertThat(r.getStatusCode()).as(String.valueOf(r.getBody())).isEqualTo(HttpStatus.CREATED);
        assertThat((String) r.getBody().get("complaintRef")).matches("CMP-[0-9A-F]{8}");
        assertThat(r.getBody().get("level")).isEqualTo(1);
        Instant due = Instant.parse((String) r.getBody().get("slaDueAt"));
        assertThat(Duration.between(Instant.now(), due)).isBetween(Duration.ofHours(23), Duration.ofHours(25));
        UUID id = UUID.fromString((String) r.getBody().get("id"));
        Map<String, Object> row = su.queryForMap("SELECT * FROM complaints WHERE id = ?", id);
        assertThat(row).containsEntry("status", "new").containsEntry("privacy", false).containsEntry("channel", "phone");
        assertThat(new String((byte[]) row.get("description_enc"), java.nio.charset.StandardCharsets.ISO_8859_1)).doesNotContain("Charged twice");
        assertThat(kinds(id)).containsExactly("opened");
        List<Map<String, Object>> ev = su.queryForList("SELECT payload::text AS p FROM outbox_events WHERE event_type = 'engagement.complaint.opened.v1' AND aggregate_id = ?", id);
        assertThat(ev).hasSize(1);
        assertThat(ev.get(0).get("p").toString()).contains("\"level\"").contains(id.toString()).doesNotContain("Charged").doesNotContain("billing");
        assertThat(su.queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND entity_id = ? AND action = 'engagement.complaint_opened'", Integer.class, c.id(), id)).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM complaints c WHERE c.id = ? AND position('Charged' in encode(c.description_enc, 'escape')) > 0", id)).isZero();
    }

    @Test
    void chatComplaintOpensAtL1AndTheAcknowledgementIsRequestedInTheSameTransactionWithTheReferenceOnly() {
        Clinic c = clinic();
        template(c.id(), "complaint_ack");
        String ph = phone();
        UUID p = patient(c.id(), ph, "Asha Rao");
        String ref = inTenantTx(c.id(), () -> refs.refFor(p));
        ResponseEntity<Map> r = chat(c, ref, "service", "Nobody told me where to go", UUID.randomUUID().toString());
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        String number = (String) r.getBody().get("complaintRef");
        UUID id = idOf(c, number);
        Map<String, Object> row = su.queryForMap("SELECT level, status, channel, created_at, patient_id FROM complaints WHERE id = ?", id);
        assertThat(row).containsEntry("level", 1).containsEntry("status", "new").containsEntry("channel", "whatsapp").containsEntry("patient_id", p);
        List<Map<String, Object>> ack = su.queryForList("SELECT purpose, params_enc, created_at, not_before FROM notification_requests WHERE tenant_id = ? AND subject_id = ?", c.id(), id);
        assertThat(ack).hasSize(1);
        assertThat(ack.get(0)).containsEntry("purpose", "complaint_ack").containsEntry("not_before", null);
        long ms = Duration.between(((java.sql.Timestamp) row.get("created_at")).toInstant(), ((java.sql.Timestamp) ack.get(0).get("created_at")).toInstant()).abs().toMillis();
        assertThat(ms).as("requested with the complaint, far inside one minute").isLessThan(60_000);
        assertThat(new String((byte[]) ack.get(0).get("params_enc"), java.nio.charset.StandardCharsets.ISO_8859_1)).doesNotContain("Nobody").doesNotContain(number);
        assertThat(kinds(id)).containsExactly("opened", "patient_acked");
    }

    @Test
    void withoutAnApprovedTemplateTheComplaintStillOpensAndTheTimelineSaysTheAcknowledgementWasSkipped() {
        Clinic c = clinic();
        UUID id = chatComplaint(c, "service");
        assertThat(count("SELECT count(*) FROM notification_requests WHERE tenant_id = ? AND subject_id = ?", c.id(), id)).isZero();
        assertThat(kinds(id)).containsExactly("opened", "patient_ack_skipped");
    }

    @Test
    void theChatEntryNeedsTheEdgeIdentityForThatClinicAValidPatientAndIsIdempotent() {
        Clinic c = clinic();
        Clinic other = clinic();
        UUID p = patient(c.id(), phone(), "Asha Rao");
        String ref = inTenantTx(c.id(), () -> refs.refFor(p));
        String key = UUID.randomUUID().toString();
        ResponseEntity<Map> unauth = exchange("/internal/v1/tenants/" + c.id() + "/complaints", HttpMethod.POST, jsonBody(Map.of("patientRef", ref, "category", "billing")), Map.class);
        assertThat(unauth.getStatusCode()).isIn(HttpStatus.UNAUTHORIZED, HttpStatus.FORBIDDEN);
        assertThat(exchange("/internal/v1/tenants/" + c.id() + "/complaints", HttpMethod.POST, authedJsonBodyWithHeader(other.edge(), "Idempotency-Key", UUID.randomUUID().toString(),
                Map.of("patientRef", ref, "category", "billing")), Map.class).getStatusCode()).as("another clinic's identity").isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(chat(c, "no-such-ref", "billing", null, UUID.randomUUID().toString()).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(chat(c, ref, "mood", null, UUID.randomUUID().toString()).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(chat(c, ref, "billing", "x".repeat(2001), UUID.randomUUID().toString()).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(chat(other, ref, "billing", null, UUID.randomUUID().toString()).getStatusCode()).as("a patient reference of another clinic").isEqualTo(HttpStatus.NOT_FOUND);
        ResponseEntity<Map> first = chat(c, ref, "billing", "Overcharged", key);
        ResponseEntity<Map> replay = chat(c, ref, "billing", "Overcharged", key);
        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(replay.getBody().get("complaintRef")).isEqualTo(first.getBody().get("complaintRef"));
        assertThat(count("SELECT count(*) FROM complaints WHERE tenant_id = ?", c.id())).isEqualTo(1);
    }

    @Test
    void aPrivacyComplaintStartsAtL3WithTheStatutoryLimitOfIndiaAndTellsTheOwners() {
        Clinic c = clinic();
        template(c.id(), "complaint_escalated");
        UUID id = chatComplaint(c, "privacy");
        Map<String, Object> row = su.queryForMap("SELECT level, privacy, statutory_due_at, created_at, sla_due_at FROM complaints WHERE id = ?", id);
        assertThat(row).containsEntry("level", 3).containsEntry("privacy", true);
        Instant created = ((java.sql.Timestamp) row.get("created_at")).toInstant();
        assertThat(Duration.between(created, ((java.sql.Timestamp) row.get("statutory_due_at")).toInstant()).toDays()).isEqualTo(90);
        assertThat(Duration.between(created, ((java.sql.Timestamp) row.get("sla_due_at")).toInstant()).toDays()).isEqualTo(7);
        assertThat(count("SELECT count(*) FROM notification_requests WHERE tenant_id = ? AND purpose = 'complaint_escalated' AND subject_id = ?", c.id(), id)).isEqualTo(1);
        assertThat(kinds(id)).contains("opened", "staff_notified");
        ResponseEntity<Map> detail = exchange("/v1/complaints/" + id, HttpMethod.GET, authed(c.viewer()), Map.class);
        assertThat(((Map) detail.getBody().get("item")).get("privacy")).isEqualTo(true);
        assertThat(((Map) detail.getBody().get("item")).get("statutoryDueAt")).isNotNull();
        // India's 90 days and KSA's "without undue delay" (no number) are data in regions, not a switch in code
        assertThat(su.queryForObject("SELECT grievance_resolve_days FROM regions WHERE code = 'IN'", Integer.class)).isEqualTo(90);
        assertThat(count("SELECT count(*) FROM regions WHERE code = 'SA' AND grievance_resolve_days IS NULL")).isEqualTo(1);
    }

    @Test
    void anUnacknowledgedL1ComplaintEscalatesToL2AfterADayThenL3_andTheOwnersAreToldOncePerStep() {
        Clinic c = clinic();
        template(c.id(), "complaint_escalated");
        UUID id = chatComplaint(c, "billing");
        Instant created = su.queryForObject("SELECT created_at FROM complaints WHERE id = ?", java.sql.Timestamp.class, id).toInstant();
        assertThat(job.runFor(c.id(), created.plus(Duration.ofHours(23)))).as("not yet due").isZero();
        assertThat(count("SELECT level FROM complaints WHERE id = ?", id)).isEqualTo(1);
        job.runFor(c.id(), created.plus(Duration.ofHours(25)));
        Map<String, Object> l2 = su.queryForMap("SELECT level, status, sla_due_at FROM complaints WHERE id = ?", id);
        assertThat(l2).containsEntry("level", 2).containsEntry("status", "escalated");
        assertThat(Duration.between(created.plus(Duration.ofHours(25)), ((java.sql.Timestamp) l2.get("sla_due_at")).toInstant()).toDays()).isEqualTo(3);
        assertThat(kinds(id)).contains("escalated_auto", "staff_notified");
        assertThat(count("SELECT count(*) FROM notification_requests WHERE tenant_id = ? AND purpose = 'complaint_escalated' AND subject_id = ?", c.id(), id)).isEqualTo(1);
        assertThat(job.runFor(c.id(), created.plus(Duration.ofHours(25)))).as("the same pass again does nothing").isZero();
        job.runFor(c.id(), created.plus(Duration.ofDays(5)));
        assertThat(count("SELECT level FROM complaints WHERE id = ?", id)).isEqualTo(3);
        assertThat(count("SELECT count(*) FROM notification_requests WHERE tenant_id = ? AND purpose = 'complaint_escalated' AND subject_id = ?", c.id(), id)).isEqualTo(2);
        assertThat(job.runFor(c.id(), created.plus(Duration.ofDays(40)))).as("L3 has nobody above").isZero();
        assertThat(count("SELECT level FROM complaints WHERE id = ?", id)).isEqualTo(3);
        assertThat(count("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND entity_id = ? AND action = 'engagement.complaint_escalated'", c.id(), id)).isEqualTo(2);
    }

    @Test
    void anAcknowledgedComplaintWaitsForTheSevenDayTargetAndAResolvedOneIsNeverEscalated() {
        Clinic c = clinic();
        UUID mine = chatComplaint(c, "billing");
        UUID done = chatComplaint(c, "billing");
        Instant created = su.queryForObject("SELECT created_at FROM complaints WHERE id = ?", java.sql.Timestamp.class, mine).toInstant();
        ResponseEntity<Map> ack = step(c.owner(), mine, "acknowledge", Map.of(), UUID.randomUUID().toString());
        assertThat(ack.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(ack.getBody()).containsEntry("status", "in_progress").containsEntry("level", 1);
        assertThat(ack.getBody().get("assignedStaffName")).isNotNull();
        assertThat(step(c.owner(), done, "resolve", Map.of("resolutionNote", "Spoke to the patient", "notifyPatient", false), UUID.randomUUID().toString()).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(job.runFor(c.id(), created.plus(Duration.ofHours(30)))).isZero();
        assertThat(job.runFor(c.id(), created.plus(Duration.ofDays(8)))).isEqualTo(1);
        assertThat(count("SELECT level FROM complaints WHERE id = ?", mine)).isEqualTo(2);
        assertThat(count("SELECT level FROM complaints WHERE id = ?", done)).isEqualTo(1);
    }

    @Test
    void manualEscalationGoesUpOnlyAndIsAnsweredWithAlreadyAtLevelOtherwise() {
        Clinic c = clinic();
        UUID id = chatComplaint(c, "billing");
        assertThat(step(c.owner(), id, "escalate", Map.of("toLevel", 1, "reason", "x"), UUID.randomUUID().toString()).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(step(c.owner(), id, "escalate", Map.of("toLevel", 2), UUID.randomUUID().toString()).getStatusCode()).as("a reason is required").isEqualTo(HttpStatus.BAD_REQUEST);
        String key = UUID.randomUUID().toString();
        ResponseEntity<Map> up = step(c.owner(), id, "escalate", Map.of("toLevel", 3, "reason", "Patient is a family member of staff"), key);
        assertThat(up.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(up.getBody()).containsEntry("level", 3).containsEntry("status", "escalated");
        assertThat(step(c.owner(), id, "escalate", Map.of("toLevel", 3, "reason", "Patient is a family member of staff"), key).getStatusCode()).as("same key replays the answer").isEqualTo(HttpStatus.OK);
        ResponseEntity<Map> same = step(c.owner(), id, "escalate", Map.of("toLevel", 3, "reason", "again"), UUID.randomUUID().toString());
        assertThat(same.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(String.valueOf(same.getBody())).contains("ALREADY_AT_LEVEL");
        assertThat(step(c.owner(), id, "escalate", Map.of("toLevel", 2, "reason", "back down"), UUID.randomUUID().toString()).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(kinds(id).stream().filter("escalated_manual"::equals).count()).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM complaint_events WHERE complaint_id = ? AND kind = 'escalated_manual' AND position('family' in encode(note_enc, 'escape')) > 0", id)).as("the reason is sealed").isZero();
    }

    @Test
    void resolvingNeedsANoteTellsThePatientByReferenceOnlyAndTheTimelineShowsEveryStepWithActorAndTime() {
        Clinic c = clinic();
        template(c.id(), "complaint_ack");
        template(c.id(), "complaint_status");
        UUID id = chatComplaint(c, "staff_behaviour");
        String number = su.queryForObject("SELECT public_ref FROM complaints WHERE id = ?", String.class, id);
        assertThat(step(c.owner(), id, "resolve", Map.of("resolutionNote", " ", "notifyPatient", true), UUID.randomUUID().toString()).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        step(c.owner(), id, "acknowledge", Map.of(), UUID.randomUUID().toString());
        ResponseEntity<Map> done = step(c.owner(), id, "resolve", Map.of("resolutionNote", "Counselled the receptionist; apology given", "notifyPatient", true), UUID.randomUUID().toString());
        assertThat(done.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(done.getBody()).containsEntry("status", "resolved");
        assertThat(done.getBody().get("resolvedAt")).isNotNull();
        List<Map<String, Object>> sent = su.queryForList("SELECT params_enc FROM notification_requests WHERE tenant_id = ? AND purpose = 'complaint_status' AND subject_id = ?", c.id(), id);
        assertThat(sent).hasSize(1);
        assertThat(new String((byte[]) sent.get(0).get("params_enc"), java.nio.charset.StandardCharsets.ISO_8859_1)).doesNotContain("Counselled").doesNotContain("apology");
        ResponseEntity<Map> again = step(c.owner(), id, "resolve", Map.of("resolutionNote", "twice", "notifyPatient", false), UUID.randomUUID().toString());
        assertThat(again.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(String.valueOf(again.getBody())).contains("ALREADY_CLOSED");
        assertThat(step(c.owner(), id, "acknowledge", Map.of(), UUID.randomUUID().toString()).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        ResponseEntity<Map> detail = exchange("/v1/complaints/" + id, HttpMethod.GET, authed(c.viewer()), Map.class);
        assertThat(detail.getBody().get("description")).isEqualTo("The doctor was rude to me");
        List<Map<String, Object>> tl = (List<Map<String, Object>>) detail.getBody().get("timeline");
        assertThat(tl.stream().map(s -> s.get("kind")).toList()).containsExactly("opened", "patient_acked", "acknowledged", "resolved", "patient_notified");
        assertThat(tl.get(0)).containsEntry("actorType", "patient");
        assertThat(tl.get(2)).containsEntry("actorType", "staff");
        assertThat(tl.get(2).get("actorName")).isNotNull();
        assertThat(tl.get(3).get("note")).isEqualTo("Counselled the receptionist; apology given");
        assertThat(tl).allSatisfy(s -> assertThat(s.get("at")).isNotNull());
        assertThat(number).startsWith("CMP-");
    }

    @Test
    void theQueueNeedsInboxViewAndEveryStepInboxEdit() {
        Clinic c = clinic();
        UUID id = chatComplaint(c, "billing");
        assertThat(exchange("/v1/complaints", HttpMethod.GET, authed(c.viewer()), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(exchange("/v1/complaints/" + id, HttpMethod.GET, authed(c.viewer()), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(desk(c.viewer(), Map.of("category", "billing", "channel", "desk")).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        for (String path : List.of("acknowledge", "resolve", "escalate")) {
            assertThat(step(c.viewer(), id, path, Map.of("toLevel", 2, "reason", "r", "resolutionNote", "n"), UUID.randomUUID().toString()).getStatusCode()).as(path).isEqualTo(HttpStatus.FORBIDDEN);
        }
        assertThat(exchange("/v1/complaints", HttpMethod.GET, authed(c.nobody()), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/complaints", HttpMethod.GET, new org.springframework.http.HttpEntity<Void>(new org.springframework.http.HttpHeaders()), Map.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(desk(c.owner(), Map.of("category", "billing", "channel", "whatsapp")).getStatusCode()).as("a chat complaint comes only from the edge").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(desk(c.owner(), Map.of("category", "mood", "channel", "desk")).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void oneClinicNeverSeesOrTouchesAnothersComplaints() {
        Clinic a = clinic();
        Clinic b = clinic();
        UUID id = chatComplaint(a, "billing");
        assertThat(exchange("/v1/complaints", HttpMethod.GET, authed(b.owner()), Map.class).getBody().get("items")).isEqualTo(List.of());
        assertThat(exchange("/v1/complaints/" + id, HttpMethod.GET, authed(b.owner()), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(step(b.owner(), id, "acknowledge", Map.of(), UUID.randomUUID().toString()).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(count("SELECT level FROM complaints WHERE id = ?", id)).isEqualTo(1);
        assertThat(inTenantTx(b.id(), () -> jdbc.queryForObject("SELECT count(*) FROM complaints", Integer.class))).isZero();
        assertThat(inTenantTx(b.id(), () -> jdbc.queryForObject("SELECT count(*) FROM complaint_events", Integer.class))).isZero();
    }

    @Test
    void theEventLogIsAppendOnly() {
        Clinic c = clinic();
        UUID id = chatComplaint(c, "billing");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> su.update("UPDATE complaint_events SET kind = 'x' WHERE complaint_id = ?", id)).hasMessageContaining("append-only");
    }

    @Test
    void theQueueFiltersByStatusAndLevelAndPagesNewestFirst() {
        Clinic c = clinic();
        UUID first = chatComplaint(c, "billing");
        chatComplaint(c, "billing");
        UUID priv = chatComplaint(c, "privacy");
        step(c.owner(), first, "resolve", Map.of("resolutionNote", "done", "notifyPatient", false), UUID.randomUUID().toString());
        Map open = exchange("/v1/complaints?status=open", HttpMethod.GET, authed(c.owner()), Map.class).getBody();
        assertThat((List) open.get("items")).hasSize(2);
        assertThat(((List<Map>) open.get("items")).get(0)).doesNotContainKey("description");
        assertThat((List) exchange("/v1/complaints?status=resolved", HttpMethod.GET, authed(c.owner()), Map.class).getBody().get("items")).hasSize(1);
        List<Map> l3 = (List<Map>) exchange("/v1/complaints?level=3", HttpMethod.GET, authed(c.owner()), Map.class).getBody().get("items");
        assertThat(l3).hasSize(1);
        assertThat(l3.get(0).get("id")).isEqualTo(priv.toString());
        assertThat(exchange("/v1/complaints?status=bogus", HttpMethod.GET, authed(c.owner()), Map.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(exchange("/v1/complaints?cursor=@@", HttpMethod.GET, authed(c.owner()), Map.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void complaintsPastTheirDeadlineMoveTheComplianceHealthCardToAmberThenRed() {
        Clinic c = clinic();
        card.evict(c.id());
        assertThat(light(c, "patient_requests")).containsEntry("status", "green");
        UUID id = chatComplaint(c, "billing");
        su.update("UPDATE complaints SET sla_due_at = now() - interval '1 hour' WHERE id = ?", id);
        card.evict(c.id());
        assertThat(light(c, "patient_requests")).containsEntry("status", "amber");
        job.runFor(c.id(), Instant.now());
        su.update("UPDATE complaints SET level = 3, sla_due_at = now() - interval '1 hour' WHERE id = ?", id);
        card.evict(c.id());
        Map red = light(c, "patient_requests");
        assertThat(red).containsEntry("status", "red");
        assertThat((String) red.get("summary")).contains("top level");
        step(c.owner(), id, "resolve", Map.of("resolutionNote", "done", "notifyPatient", false), UUID.randomUUID().toString());
        card.evict(c.id());
        assertThat(light(c, "patient_requests")).containsEntry("status", "green");
    }

    private Map light(Clinic c, String code) {
        ResponseEntity<Map> r = exchange("/v1/setup/compliance-health", HttpMethod.GET, authed(c.owner()), Map.class);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        return ((List<Map>) r.getBody().get("lights")).stream().filter(l -> code.equals(l.get("code"))).findFirst().orElseThrow();
    }

    @Test
    void aChatComplaintAboutAnotherPatientsVisitIsRefusedWith404() {
        Clinic c = clinic();
        template(c.id(), "complaint_ack");
        UUID asha = patient(c.id(), phone(), "Asha Rao");
        UUID ravi = patient(c.id(), phone(), "Ravi Nair");
        UUID ravisVisit = UUID.randomUUID();
        su.update("INSERT INTO queue_entries (id, tenant_id, patient_id, department_id, doctor_id, queue_date, token_number, status) "
                + "VALUES (?,?,?,(SELECT id FROM departments WHERE tenant_id = ? AND is_default),(SELECT id FROM staff WHERE tenant_id = ? LIMIT 1),CURRENT_DATE,?,'completed')", ravisVisit, c.id(), ravi, c.id(), c.id(), 1 + (int) (Math.random() * 1_000_000));
        String ashaRef = inTenantTx(c.id(), () -> refs.refFor(asha));
        String ravisRef = inTenantTx(c.id(), () -> refs.refFor(ravi));
        Map<String, Object> body = new java.util.HashMap<>(Map.of("patientRef", ashaRef, "category", "service", "encounterId", ravisVisit.toString()));
        assertThat(exchange("/internal/v1/tenants/" + c.id() + "/complaints", HttpMethod.POST,
                authedJsonBodyWithHeader(c.edge(), "Idempotency-Key", UUID.randomUUID().toString(), body), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        body.put("patientRef", ravisRef); // the same visit, named by its own patient, is accepted
        assertThat(exchange("/internal/v1/tenants/" + c.id() + "/complaints", HttpMethod.POST,
                authedJsonBodyWithHeader(c.edge(), "Idempotency-Key", UUID.randomUUID().toString(), body), Map.class).getStatusCode()).isEqualTo(HttpStatus.CREATED);
    }
}
