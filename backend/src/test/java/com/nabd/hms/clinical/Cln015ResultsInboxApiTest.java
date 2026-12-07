package com.nabd.hms.clinical;

import com.nabd.hms.common.OutboxEvent;
import com.nabd.hms.lab.LabCriticalService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CLN-015: the doctor's results inbox. A released result files one row for the ordering doctor; a critical one sorts first with the lab's
 * clock and is closed only by a read-back from a licensed doctor, which stops the PHL-050 escalation; the patient message is a secure link
 * (the WhatsApp text names nothing); 'add to next visit' reaches the next visit's summary; every state change is audited.
 */
@SuppressWarnings({"unchecked", "rawtypes"})
class Cln015ResultsInboxApiTest extends Cln015Base {

    @Autowired
    private ResultsInboxConsumer consumer;
    @Autowired
    private LabCriticalService critical;
    @Autowired
    private com.nabd.hms.messaging.NotificationService notifications;

    private static String id(Map<String, Object> m) {
        return (String) m.get("id");
    }

    // ---- AC1 + AC2 (first): released results reach the ordering doctor's inbox only; critical first, with the lab's acknowledgement clock ----
    @Test
    void releasedResultsReachTheOrderingDoctorsInboxCriticalFirst() {
        Clinic c = clinic();
        Sample normal = validated(c, "4.0");
        Sample crit = validated(c, "6.1");
        deliver();

        List<Map<String, Object>> mine = items(c.doctor(), "?filter=new");
        assertThat(mine).hasSize(2);
        Map<String, Object> first = mine.get(0);
        assertThat(first).containsEntry("flag", "critical").containsEntry("test", "Potassium").containsEntry("status", "new").containsEntry("sourceKind", "lab");
        assertThat(first.get("value").toString()).contains("6.1").contains("mmol/L");
        assertThat(first.get("patientId")).isEqualTo(crit.patientId());
        Instant due = Instant.parse((String) first.get("ackDueAt"));
        Instant raised = Instant.parse((String) first.get("releasedAt"));
        assertThat(Duration.between(raised, due).toSeconds()).as("the lab's PHL-050 limit (15 min, decision CLN-015-D1), not a second clock").isBetween(14 * 60 + 50L, 15 * 60 + 10L);
        assertThat(mine.get(1)).containsEntry("flag", "normal").containsEntry("patientId", normal.patientId());
        assertThat(mine.get(1).get("ackDueAt")).isNull();

        Map body = inbox(c.doctor(), "?filter=all").getBody();
        assertThat(body).containsEntry("newCount", 2).containsEntry("criticalCount", 1);
        assertThat(items(c.doctor(), "?filter=critical")).hasSize(1);

        // own results only; clinical:approve sees the clinic's
        assertThat(items(c.other(), "")).isEmpty();
        assertThat(items(c.approver(), "?filter=all")).hasSize(2);
        assertThat(acknowledge(c.other(), id(first), Map.of("outcome", "critical_acknowledged", "readBack", "6.1")).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    // ---- cursor pagination keeps the order across pages ----
    @Test
    void cursorPagesKeepCriticalFirst() {
        Clinic c = clinic();
        validated(c, "4.0");
        validated(c, "4.2");
        Sample crit = validated(c, "6.3");
        deliver();
        ResponseEntity<Map> p1 = inbox(c.doctor(), "?filter=all&limit=1");
        List<Map<String, Object>> a = (List<Map<String, Object>>) p1.getBody().get("items");
        assertThat(a).hasSize(1);
        assertThat(a.get(0).get("patientId")).isEqualTo(crit.patientId());
        String cursor = (String) p1.getBody().get("nextCursor");
        assertThat(cursor).isNotBlank();
        ResponseEntity<Map> p2 = inbox(c.doctor(), "?filter=all&limit=1&cursor=" + cursor);
        List<Map<String, Object>> b = (List<Map<String, Object>>) p2.getBody().get("items");
        assertThat(b).hasSize(1).first().satisfies(x -> assertThat(x.get("flag")).isEqualTo("normal"));
        ResponseEntity<Map> p3 = inbox(c.doctor(), "?filter=all&limit=1&cursor=" + p2.getBody().get("nextCursor"));
        assertThat((List) p3.getBody().get("items")).hasSize(1);
        assertThat(p3.getBody().get("nextCursor")).isNull();
        assertThat(inbox(c.doctor(), "?filter=all&cursor=not-a-cursor").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(inbox(c.doctor(), "?filter=bogus").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    // ---- AC2 (second) + AC6: critical needs a read-back; acknowledging records it, stops the escalation, audits and publishes ----
    @Test
    void acknowledgingACriticalValueRecordsTheReadBackStopsEscalationAndIsAudited() {
        Clinic c = clinic();
        Sample s = validated(c, "6.1");
        deliver();
        Map<String, Object> row = items(c.doctor(), "?filter=critical").get(0);
        String rid = id(row);
        UUID alert = one(c, "SELECT id FROM lab_critical_alerts WHERE tenant_id = ? AND result_id = ?::uuid", UUID.class, c.t().id(), s.resultId());
        assertThat(one(c, "SELECT status FROM lab_critical_alerts WHERE id = ?", String.class, alert)).isEqualTo("open");

        assertThat(acknowledge(c.doctor(), rid, Map.of("outcome", "reviewed")).getStatusCode()).as("a critical value is not just 'reviewed'").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(acknowledge(c.doctor(), rid, Map.of("outcome", "critical_acknowledged")).getStatusCode()).as("no read-back").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(acknowledge(c.doctor(), rid, Map.of("outcome", "critical_acknowledged", "readBack", "   ")).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(one(c, "SELECT status FROM result_reviews WHERE id = ?::uuid", String.class, rid)).isEqualTo("new");

        ResponseEntity<Map> ok = acknowledge(c.doctor(), rid, Map.of("outcome", "critical_acknowledged", "readBack", "Potassium six point one, repeat ordered", "addToNextVisit", false));
        assertThat(ok.getStatusCode()).as("%s", ok.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(ok.getBody()).containsEntry("status", "critical_acknowledged");
        assertThat(ok.getBody().get("acknowledgedAt")).isNotNull();

        Map<String, Object> stored = inTenantTx(c.t().id(), () -> jdbc.queryForMap("SELECT status, read_back, reviewed_by, reviewed_at, licence_no FROM result_reviews WHERE id = ?::uuid", rid));
        assertThat(stored).containsEntry("status", "critical_acknowledged").containsEntry("read_back", "Potassium six point one, repeat ordered");
        assertThat(stored.get("reviewed_by")).isEqualTo(c.doctorId());
        assertThat(stored.get("reviewed_at")).isNotNull();
        assertThat(stored.get("licence_no")).isNotNull();

        // the lab's escalation is closed: no later step runs
        assertThat(one(c, "SELECT status FROM lab_critical_alerts WHERE id = ?", String.class, alert)).isEqualTo("acknowledged");
        assertThat(inTenantTx(c.t().id(), () -> critical.runDue(Instant.now().plus(Duration.ofHours(1))))).isZero();
        assertThat(items(c.doctor(), "?filter=new")).isEmpty();
        assertThat(items(c.doctor(), "?filter=all")).hasSize(1).first().satisfies(x -> assertThat(x.get("ackDueAt")).isNull());

        // a second acknowledgement is refused
        ResponseEntity<Map> again = acknowledge(c.doctor(), rid, Map.of("outcome", "critical_acknowledged", "readBack", "again"));
        assertThat(again.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(again.getBody()).containsEntry("code", "ALREADY_ACKNOWLEDGED");

        // AC6: reviewer, time and outcome are in the audit trail (the read-back text is not)
        Map<String, Object> audit = inTenantTx(c.t().id(), () -> jdbc.queryForMap("SELECT actor_id, action, after::text AS after FROM audit_log WHERE tenant_id = ? AND action = 'clinical.result_critical_acknowledged'", c.t().id()));
        assertThat(audit.get("actor_id")).isEqualTo(c.doctorId());
        assertThat((String) audit.get("after")).contains("critical_acknowledged").contains("readBackRecorded").doesNotContain("six point one");
        assertThat(one(c, "SELECT count(*) FROM outbox_cloudevents WHERE tenant_id = ? AND envelope->>'type' = 'clinical.result.acknowledged.v1' AND envelope->'data'->>'reviewId' = ?",
                Integer.class, c.t().id(), rid)).isEqualTo(1);
    }

    // ---- a plain result: reviewed; licence rule; unlicensed staff refused ----
    @Test
    void reviewingAPlainResultNeedsALicensedClinicianAndIsAudited() {
        Clinic c = clinic();
        validated(c, "4.1");
        deliver();
        String rid = id(items(c.doctor(), "?filter=new").get(0));
        assertThat(acknowledge(c.doctor(), rid, Map.of("outcome", "critical_acknowledged", "readBack", "x")).getStatusCode()).as("not critical").isEqualTo(HttpStatus.BAD_REQUEST);

        inTenantTx(c.t().id(), () -> jdbc.update("UPDATE staff SET is_clinician = false WHERE id = ?", c.doctorId()));
        ResponseEntity<Map> refused = acknowledge(c.doctor(), rid, Map.of("outcome", "reviewed"));
        assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(refused.getBody().get("type").toString()).endsWith("not-licensed-clinician");
        inTenantTx(c.t().id(), () -> jdbc.update("UPDATE staff SET is_clinician = true WHERE id = ?", c.doctorId()));

        assertThat(acknowledge(c.doctor(), rid, Map.of("outcome", "reviewed")).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(one(c, "SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'clinical.result_reviewed' AND actor_id = ?", Integer.class, c.t().id(), c.doctorId())).isEqualTo(1);
        assertThat(items(c.doctor(), "?filter=new")).isEmpty();
    }

    // ---- consumer: replay and other tenants ----
    @Test
    void theConsumerIsIdempotentAndTenantScoped() throws Exception {
        Clinic c = clinic();
        Sample s = validated(c, "4.4");
        deliver();
        assertThat(items(c.doctor(), "?filter=all")).hasSize(1);
        String payload = "{\"resultIds\":[\"" + s.resultId() + "\"],\"orderId\":\"" + s.orderId() + "\",\"sampleId\":\"" + s.id() + "\",\"critical\":false}";
        consumer.handle(new OutboxEvent(1L, c.t().id(), "lab.result.validated.v1", payload, 0));
        consumer.handle(new OutboxEvent(2L, c.t().id(), "lab.result.validated.v1", payload, 0));
        assertThat(one(c, "SELECT count(*) FROM result_reviews WHERE tenant_id = ? AND source_id = ?::uuid", Integer.class, c.t().id(), s.resultId())).isEqualTo(1);

        // another clinic's doctor sees nothing, and the same result id replayed under another tenant files nothing
        Clinic other = clinic();
        assertThat(items(other.doctor(), "?filter=all")).isEmpty();
        consumer.handle(new OutboxEvent(3L, other.t().id(), "lab.result.validated.v1", payload, 0));
        assertThat(one(other, "SELECT count(*) FROM result_reviews WHERE tenant_id = ?", Integer.class, other.t().id())).isZero();
        assertThat(acknowledge(other.doctor(), items(c.doctor(), "?filter=all").get(0).get("id").toString(), Map.of("outcome", "reviewed")).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    // ---- AC4: message the patient: a secure link, a WhatsApp text that names nothing ----
    @Test
    void messagingThePatientSendsOnlyASecureLinkNotice() {
        Clinic c = clinic();
        Sample s = validated(c, "4.8");
        deliver();
        String rid = id(items(c.doctor(), "?filter=new").get(0));
        String secret = "your potassium result needs a repeat test";
        ResponseEntity<Map> r = exchange("/v1/clinical/results-inbox/" + rid + "/message", HttpMethod.POST, authedJsonBody(c.doctor(), Map.of("text", secret, "lang", "en")), Map.class);
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(r.getBody().get("notificationId")).isNotNull();

        UUID req = inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT id FROM notification_requests WHERE tenant_id = ? AND subject_id = ?::uuid AND purpose = 'secure_link'", UUID.class, c.t().id(), rid));
        List<String> params = notifications.claim(req).params();
        String all = String.join("|", params);
        assertThat(all).contains("/").doesNotContain("otassium").doesNotContain("repeat").doesNotContain("4.8").doesNotContain("Result Person");
        assertThat(one(c, "SELECT messaged_at IS NOT NULL FROM result_reviews WHERE id = ?::uuid", Boolean.class, rid)).isTrue();
        assertThat(one(c, "SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'clinical.result_messaged'", Integer.class, c.t().id())).isEqualTo(1);
        assertThat(one(c, "SELECT count(*) FROM audit_log WHERE tenant_id = ? AND after::text ILIKE '%repeat test%'", Integer.class, c.t().id())).as("the text is only behind the link").isZero();

        // no consent: 409 NO_CONSENT and nothing is sent
        Sample s2 = validated(c, "4.9");
        deliver();
        String rid2 = id(items(c.doctor(), "?filter=new").stream().filter(x -> s2.patientId().equals(x.get("patientId"))).findFirst().orElseThrow());
        inTenantTx(c.t().id(), () -> jdbc.update("DELETE FROM consents WHERE tenant_id = ? AND patient_id = ?::uuid", c.t().id(), s2.patientId()));
        inTenantTx(c.t().id(), () -> jdbc.update("INSERT INTO consents (tenant_id, patient_id, consent_type, withdrawn_at) VALUES (?,?::uuid,'data_processing', now())", c.t().id(), s2.patientId()));
        ResponseEntity<Map> no = exchange("/v1/clinical/results-inbox/" + rid2 + "/message", HttpMethod.POST, authedJsonBody(c.doctor(), Map.of("text", "hello")), Map.class);
        assertThat(no.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(no.getBody()).containsEntry("code", "NO_CONSENT");
        assertThat(one(c, "SELECT messaged_at IS NULL FROM result_reviews WHERE id = ?::uuid", Boolean.class, rid2)).isTrue();
        assertThat(exchange("/v1/clinical/results-inbox/" + rid2 + "/message", HttpMethod.POST, authedJsonBody(c.other(), Map.of("text", "hello")), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    // ---- AC5: 'add to next visit' shows in the next visit's summary, and only there ----
    @Test
    void addToNextVisitShowsInTheNextVisitsSummaryOnly() throws Exception {
        Clinic c = clinic();
        Sample s = validated(c, "4.3");
        deliver();
        String rid = id(items(c.doctor(), "?filter=new").get(0));
        assertThat(acknowledge(c.doctor(), rid, Map.of("outcome", "reviewed", "addToNextVisit", true)).getStatusCode()).isEqualTo(HttpStatus.OK);
        Thread.sleep(20); // the next visit is created after the review
        String next = checkIn(c, s.patientId(), c.doctorId());
        Map summary = exchange("/v1/clinical/visits/" + next + "/summary", HttpMethod.GET, authed(c.doctor()), Map.class).getBody();
        List<Map<String, Object>> agenda = (List<Map<String, Object>>) summary.get("resultsAgenda");
        assertThat(agenda).hasSize(1);
        assertThat(agenda.get(0)).containsEntry("reviewId", rid).containsEntry("test", "Potassium");
        Map before = exchange("/v1/clinical/visits/" + s.entryId() + "/summary", HttpMethod.GET, authed(c.doctor()), Map.class).getBody();
        assertThat((List) before.get("resultsAgenda")).as("the visit the result came from").isEmpty();
        String third = checkIn(c, s.patientId(), c.otherId());
        assertThat((List) exchange("/v1/clinical/visits/" + third + "/summary", HttpMethod.GET, authed(c.other()), Map.class).getBody().get("resultsAgenda"))
                .as("only the first visit after the review").isEmpty();
    }
}
