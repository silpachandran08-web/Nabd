package com.nabd.hms.platform.incident;

import com.nabd.hms.common.DomainEventType;
import com.nabd.hms.common.EventPublisher;
import com.nabd.hms.common.OutboxEvent;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** PLT-051: breach cases, regulator clocks, DPO paging, notification log, drill mode, closing, the alert intake and who may do what. */
class Plt051IncidentApiTest extends ApiTestBase {

    @Autowired DpoPager pager;
    @Autowired AuditChainFailureIntake intake;
    @Autowired EventPublisher publisher;

    private String operator(String role) {
        return platformLoginAndGetAccessToken(seedOperator("op-" + UUID.randomUUID() + "@nabd.internal", role, false));
    }

    private SeededTenant clinic(String region) {
        UUID id = UUID.randomUUID();
        String slug = "i" + id.toString().replace("-", "").substring(0, 12);
        jdbc.update("INSERT INTO tenants (id, slug, name, region_code, status, timezone, data_gate, consent_default_deny, day_start_minute) VALUES (?,?,?,?,'active','UTC','live',false,0)",
                id, slug, "Incident Clinic " + slug, region);
        return tenantHandle(id, slug);
    }

    @SuppressWarnings("unchecked")
    private ResponseEntity<Map> open(String op, Instant detected, List<UUID> tenants, boolean drill) {
        return exchange("/v1/platform/incidents", HttpMethod.POST, authedJsonBody(op, Map.of("severity", "high", "category", "data_exposure",
                "detectedAt", detected.toString(), "summary", "Unauthorised read of an export bucket", "drill", drill,
                "affectedTenantIds", tenants.stream().map(UUID::toString).toList())), Map.class);
    }

    private ResponseEntity<Map> notify(String op, String id, String recipient, String channel, String template, List<UUID> tenants) {
        return exchange("/v1/platform/incidents/" + id + "/notifications", HttpMethod.POST, authedJsonBody(op, Map.of("recipientType", recipient,
                "channel", channel, "templateId", template, "tenantIds", tenants.stream().map(UUID::toString).toList())), Map.class);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> detail(String op, String id) {
        return exchange("/v1/platform/incidents/" + id, HttpMethod.GET, authed(op), Map.class).getBody();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> clock(Map<String, Object> d, String key) {
        return ((List<Map<String, Object>>) d.get("clocks")).stream().filter(c -> key.equals(c.get("key"))).findFirst().orElseThrow();
    }

    @Test
    void openingAnIndiaCaseStartsBothClocksAtDetectionAndAuditsItWithoutPhi() {
        SeededTenant t = clinic("IN");
        String dpo = operator("compliance_dpo");
        Instant detected = Instant.now().minus(30, ChronoUnit.MINUTES).truncatedTo(ChronoUnit.SECONDS);
        ResponseEntity<Map> r = exchange("/v1/platform/incidents", HttpMethod.POST, authedJsonBody(dpo, Map.of("severity", "high", "category", "data_exposure",
                "detectedAt", detected.toString(), "summary", "Patient 9876543210 export read by an unknown party", "affectedTenantIds", List.of(t.id().toString()),
                "affectedRecordsEstimate", 120)), Map.class);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        String id = (String) r.getBody().get("caseId");
        assertThat(Instant.parse((String) r.getBody().get("certInDueAt"))).isEqualTo(detected.plus(6, ChronoUnit.HOURS));
        assertThat(Instant.parse((String) r.getBody().get("dpdpDueAt"))).isEqualTo(detected.plus(72, ChronoUnit.HOURS));

        Map<String, Object> d = detail(dpo, id);
        assertThat(d.get("status")).isEqualTo("open");
        assertThat(d.get("region")).isEqualTo("IN");
        assertThat(clock(d, "cert_in").get("state")).isEqualTo("running");
        assertThat((String) d.get("summary")).doesNotContain("9876543210").contains("[redacted]"); // no PHI stored
        assertThat(new org.springframework.jdbc.core.JdbcTemplate(superuserDataSource()).queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id IS NULL AND action = 'platform_incident.opened' AND entity_id = ?", Integer.class, UUID.fromString(id))).isEqualTo(1);
    }

    @Test
    void clockTurnsRedAtSeventyFivePercentAndOverdueAfterTheDueTime() {
        SeededTenant t = clinic("IN");
        String op = operator("compliance_dpo");
        Map<String, Object> red = detail(op, (String) open(op, Instant.now().minus(280, ChronoUnit.MINUTES), List.of(t.id()), false).getBody().get("caseId")); // 4 h 40 min of 6 h
        assertThat(clock(red, "cert_in").get("state")).isEqualTo("red");
        assertThat(clock(red, "dpdp_board").get("state")).isEqualTo("running");
        Map<String, Object> late = detail(op, (String) open(op, Instant.now().minus(7, ChronoUnit.HOURS), List.of(t.id()), false).getBody().get("caseId"));
        assertThat(clock(late, "cert_in").get("state")).isEqualTo("overdue");
    }

    @Test
    void openingACaseQueuesTheEventAndThePagerEmailsTheDpoOncePerCase() throws Exception {
        SeededTenant t = clinic("IN");
        operator("compliance_dpo");
        String op = operator("super_admin");
        String id = (String) open(op, Instant.now(), List.of(t.id()), false).getBody().get("caseId");
        String payload = inTenantTx(t.id(), () -> jdbc.queryForObject("SELECT payload::text FROM outbox_events WHERE event_type = 'platform.incident.opened.v1' AND aggregate_id = ?",
                String.class, UUID.fromString(id)));
        assertThat(payload).contains(id).doesNotContain("Unauthorised");
        OutboxEvent ev = new OutboxEvent(1, t.id(), "platform.incident.opened.v1", payload, 0);
        assertThat(pager.callsExternalProvider()).isTrue(); // runs outside a transaction (no connection held across SMTP)
        pager.handle(ev);
        pager.handle(ev); // an outbox retry must not page twice
        assertThat(jdbc.queryForObject("SELECT count(*) FROM master.incident_events WHERE case_id = ? AND kind = 'page'", Integer.class, UUID.fromString(id))).isEqualTo(1);
        Map<String, Object> page = jdbc.queryForMap("SELECT detail->>'recipients' AS r, detail->>'sent' AS s FROM master.incident_events WHERE case_id = ? AND kind = 'page'", UUID.fromString(id));
        assertThat(Integer.parseInt((String) page.get("r"))).isGreaterThanOrEqualTo(1);
        assertThat(page.get("s")).isEqualTo(page.get("r"));
    }

    @Test
    void aCaseWithNoClinicIsPagedDirectlyAndNeedsARegion() {
        operator("compliance_dpo");
        String op = operator("compliance_dpo");
        ResponseEntity<Map> noRegion = exchange("/v1/platform/incidents", HttpMethod.POST, authedJsonBody(op, Map.of("severity", "low", "category", "lost_device",
                "detectedAt", Instant.now().toString(), "summary", "Laptop lost")), Map.class);
        assertThat(noRegion.getStatusCode().value()).isEqualTo(422);
        assertThat(noRegion.getBody().get("title")).isEqualTo("REGION_REQUIRED");
        ResponseEntity<Map> ok = exchange("/v1/platform/incidents", HttpMethod.POST, authedJsonBody(op, Map.of("severity", "low", "category", "lost_device",
                "detectedAt", Instant.now().toString(), "summary", "Laptop lost", "region", "IN")), Map.class);
        assertThat(ok.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM master.incident_events WHERE case_id = ? AND kind = 'page'", Integer.class, UUID.fromString((String) ok.getBody().get("caseId")))).isEqualTo(1);
    }

    @Test
    void notificationsAreLoggedWithChannelAndTemplateVersionAndTheRegulatorFormStopsItsClock() {
        SeededOwner owner = seedOwner("owner-" + UUID.randomUUID() + "@clinic.test");
        SeededTenant t = seedClinicInBrand(seedBrand(owner, "Incident Brand"));
        String op = operator("compliance_dpo");
        String id = (String) open(op, Instant.now(), List.of(t.id()), false).getBody().get("caseId");

        ResponseEntity<Map> reg = notify(op, id, "regulator", "regulator_form", "cert_in_report", List.of());
        assertThat(reg.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(reg.getBody().get("mode")).isEqualTo("recorded"); // the DPO files the form; the platform logs it
        ResponseEntity<Map> clinic = notify(op, id, "tenant", "email", "clinic_owner_incident_notice", List.of(t.id()));
        assertThat(clinic.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(clinic.getBody().get("mode")).isEqualTo("sent");
        assertThat(clinic.getBody().get("sent")).isEqualTo(1);
        assertThat(notify(op, id, "patient", "whatsapp", "patient_incident_notice", List.of()).getBody().get("mode")).isEqualTo("recorded");

        Map<String, Object> d = detail(op, id);
        assertThat(d.get("status")).isEqualTo("notified");
        assertThat(clock(d, "cert_in").get("state")).isEqualTo("met");
        assertThat(clock(d, "dpdp_board").get("state")).isEqualTo("running");
        List<Map<String, Object>> log = ((List<Map<String, Object>>) d.get("timeline")).stream().filter(e -> "notification".equals(e.get("kind"))).toList();
        assertThat(log).hasSize(3);
        Map<String, Object> first = (Map<String, Object>) log.get(0).get("detail");
        assertThat(first).containsEntry("channel", "regulator_form").containsEntry("templateId", "cert_in_report").containsEntry("templateVersion", 1);
        assertThat(log.get(0).get("at")).isNotNull();
    }

    @Test
    void badNotificationsAreRefusedAndAClosedCaseTakesNoMoreWrites() {
        SeededTenant t = clinic("IN");
        SeededTenant other = clinic("IN");
        String dpo = operator("compliance_dpo");
        String id = (String) open(dpo, Instant.now(), List.of(t.id()), false).getBody().get("caseId");
        assertThat(notify(dpo, id, "regulator", "regulator_form", "no_such_template", List.of()).getBody().get("title")).isEqualTo("UNKNOWN_TEMPLATE");
        assertThat(notify(dpo, id, "tenant", "email", "cert_in_report", List.of()).getBody().get("title")).isEqualTo("TEMPLATE_RECIPIENT_MISMATCH");
        assertThat(notify(dpo, id, "regulator", "whatsapp", "cert_in_report", List.of()).getBody().get("title")).isEqualTo("CHANNEL_NOT_ALLOWED");
        assertThat(notify(dpo, id, "tenant", "email", "clinic_owner_incident_notice", List.of(other.id())).getBody().get("title")).isEqualTo("TENANT_NOT_AFFECTED");

        ResponseEntity<Map> close = exchange("/v1/platform/incidents/" + id + "/close", HttpMethod.POST, authedJsonBody(dpo, Map.of("rootCause", "Misconfigured bucket policy", "actions", List.of("Policy fixed"))), Map.class);
        assertThat(close.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(notify(dpo, id, "regulator", "regulator_form", "cert_in_report", List.of()).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(notify(dpo, id, "regulator", "regulator_form", "cert_in_report", List.of()).getBody().get("title")).isEqualTo("CASE_CLOSED");
        assertThat(exchange("/v1/platform/incidents/" + id + "/close", HttpMethod.POST, authedJsonBody(dpo, Map.of("rootCause", "again")), Map.class).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(exchange("/v1/platform/incidents/" + id + "/notes", HttpMethod.POST, authedJsonBody(dpo, Map.of("text", "late")), Map.class).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(detail(dpo, id).get("status")).isEqualTo("closed");
    }

    @Test
    void onlyTheDpoClosesACaseAndOnlyIncidentOperatorsReadOrWrite() {
        SeededTenant t = clinic("IN");
        String dpo = operator("compliance_dpo");
        String id = (String) open(dpo, Instant.now(), List.of(t.id()), false).getBody().get("caseId");
        String superAdmin = operator("super_admin");
        // a super admin may run the case but not sign it off
        assertThat(exchange("/v1/platform/incidents/" + id + "/notes", HttpMethod.POST, authedJsonBody(superAdmin, Map.of("text", "Contained the bucket")), Map.class).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(exchange("/v1/platform/incidents/" + id + "/close", HttpMethod.POST, authedJsonBody(superAdmin, Map.of("rootCause", "x")), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(detail(dpo, id).get("status")).isNotEqualTo("closed");
        for (String role : List.of("sre", "billing", "support_engineer", "implementation", "commercial")) {
            String other = operator(role);
            assertThat(exchange("/v1/platform/incidents", HttpMethod.GET, authed(other), Map.class).getStatusCode()).as(role).isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(open(other, Instant.now(), List.of(t.id()), false).getStatusCode()).as(role).isEqualTo(HttpStatus.FORBIDDEN);
        }
        // a clinic user never reaches the operator plane
        SeededTenant clinicWithStaff = seedTenant();
        String staff = loginAndGetAccessToken(seedStaff(clinicWithStaff, seedFullAccessRole(clinicWithStaff.id()), "i51@clinic.test", "+919500051001", false));
        assertThat(exchange("/v1/platform/incidents/" + id, HttpMethod.GET, authed(staff), Map.class).getStatusCode().value()).isIn(401, 403);
    }

    @Test
    void drillRunsTheWholeFlowWithoutSendingAndRecordsTheDrillDatePerClinic() {
        SeededOwner owner = seedOwner("drill-" + UUID.randomUUID() + "@clinic.test");
        SeededTenant t = seedClinicInBrand(seedBrand(owner, "Drill Brand"));
        String dpo = operator("compliance_dpo");
        String id = (String) open(dpo, Instant.now(), List.of(t.id()), true).getBody().get("caseId");
        assertThat(notify(dpo, id, "regulator", "regulator_form", "cert_in_report", List.of()).getBody().get("mode")).isEqualTo("simulated");
        ResponseEntity<Map> clinic = notify(dpo, id, "tenant", "email", "clinic_owner_incident_notice", List.of());
        assertThat(clinic.getBody().get("mode")).isEqualTo("simulated");
        assertThat(clinic.getBody().get("sent")).isEqualTo(0); // no real owner mail in a drill
        assertThat(clock(detail(dpo, id), "cert_in").get("state")).isEqualTo("met"); // the drill's own clock still runs and stops

        assertThat(drillDate(dpo, t.id())).isNull();
        assertThat(exchange("/v1/platform/incidents/" + id + "/close", HttpMethod.POST, authedJsonBody(dpo, Map.of("rootCause", "Game day")), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(drillDate(dpo, t.id())).isNotNull();
        // a real case never moves the drill date
        SeededTenant t2 = clinic("IN");
        String real = (String) open(dpo, Instant.now(), List.of(t2.id()), false).getBody().get("caseId");
        exchange("/v1/platform/incidents/" + real + "/close", HttpMethod.POST, authedJsonBody(dpo, Map.of("rootCause", "Real")), Map.class);
        assertThat(drillDate(dpo, t2.id())).isNull();
    }

    @SuppressWarnings("unchecked")
    private String drillDate(String op, UUID tenant) {
        List<Map<String, Object>> rows = exchange("/v1/platform/incidents/drill-status", HttpMethod.GET, authed(op), List.class).getBody();
        return rows.stream().filter(r -> tenant.toString().equals(r.get("tenantId"))).map(r -> (String) r.get("lastDrillAt")).findFirst().orElse(null);
    }

    @Test
    void aCaseSpansOneRegionAndSaudiCasesHaveNoRegulatorClockYet() {
        SeededTenant in = clinic("IN");
        SeededTenant sa = clinic("SA");
        String op = operator("compliance_dpo");
        ResponseEntity<Map> mixed = open(op, Instant.now(), List.of(in.id(), sa.id()), false);
        assertThat(mixed.getStatusCode().value()).isEqualTo(422);
        assertThat(mixed.getBody().get("title")).isEqualTo("MIXED_REGIONS");
        ResponseEntity<Map> ksa = open(op, Instant.now(), List.of(sa.id()), false);
        assertThat(ksa.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(ksa.getBody().get("certInDueAt")).isNull();
        assertThat(((List<?>) detail(op, (String) ksa.getBody().get("caseId")).get("clocks"))).isEmpty();
        assertThat(open(op, Instant.now(), List.of(UUID.randomUUID()), false).getBody().get("title")).isEqualTo("UNKNOWN_TENANT");
        assertThat(open(op, Instant.now().plus(1, ChronoUnit.HOURS), List.of(in.id()), false).getBody().get("title")).isEqualTo("DETECTED_IN_FUTURE");
    }

    @Test
    void auditChainFailureAlertOpensOneCaseWhoseClockStartsAtTheAlertAndDoesNotRepeat() {
        SeededTenant t = clinic("IN");
        operator("compliance_dpo");
        inTenantTx(t.id(), () -> publisher.publish(t.id(), DomainEventType.AUDIT_CHAIN_VERIFY_FAILED, t.id(), Map.of("firstBadId", 7, "incremental", false)));
        Map<String, Object> ob = inTenantTx(t.id(), () -> jdbc.queryForMap("SELECT id, created_at FROM outbox_events WHERE event_type = 'shared.audit_chain.verify_failed.v1'"));
        OutboxEvent ev = new OutboxEvent(((Number) ob.get("id")).longValue(), t.id(), "shared.audit_chain.verify_failed.v1", "{}", 0);
        inTenantTx(t.id(), () -> intake.handle(ev));
        inTenantTx(t.id(), () -> intake.handle(ev)); // the nightly repeat or an outbox retry
        assertThat(jdbc.queryForObject("SELECT count(*) FROM master.incident_cases WHERE ?::uuid = ANY(affected_tenant_ids)", Integer.class, t.id())).isEqualTo(1);
        Map<String, Object> c = jdbc.queryForMap("SELECT source, category, severity, detected_at, cert_in_due_at FROM master.incident_cases WHERE ?::uuid = ANY(affected_tenant_ids)", t.id());
        assertThat(c.get("source")).isEqualTo("alert");
        assertThat(c.get("category")).isEqualTo("audit_chain_verify_failed");
        assertThat(((java.sql.Timestamp) c.get("detected_at")).toInstant()).isEqualTo(((java.sql.Timestamp) ob.get("created_at")).toInstant());
        assertThat(((java.sql.Timestamp) c.get("cert_in_due_at")).toInstant()).isEqualTo(((java.sql.Timestamp) ob.get("created_at")).toInstant().plus(6, ChronoUnit.HOURS));
    }

    @Test
    void aPurgedOutboxRowStillOpensTheCaseAtHandlerTimeAndTheDatabaseRefusesASecondOpenAlertCase() {
        SeededTenant t = clinic("IN");
        operator("compliance_dpo");
        Instant before = Instant.now();
        // Opus #5: the outbox row is gone (retention / late retry): the handler must not dead-letter, it falls back to now
        intake.handle(new OutboxEvent(987654321L, t.id(), "shared.audit_chain.verify_failed.v1", "{}", 0));
        Map<String, Object> c = jdbc.queryForMap("SELECT detected_at, summary FROM master.incident_cases WHERE ?::uuid = ANY(affected_tenant_ids)", t.id());
        assertThat(((java.sql.Timestamp) c.get("detected_at")).toInstant()).isBetween(before.minusSeconds(5), Instant.now().plusSeconds(5));
        assertThat((String) c.get("summary")).contains("detectedAtFallback=true");
        // Opus #6: V5531's partial unique index is the guard against two concurrent deliveries
        assertThatThrownBy(() -> jdbc.update("INSERT INTO master.incident_cases (id, region, severity, category, summary, detected_at, source, affected_tenant_ids, "
                + "cert_in_due_at, dpdp_due_at, market_clocks, drill) VALUES (gen_random_uuid(), 'IN', 'high', 'audit_chain_verify_failed', 'x', now(), 'alert', ARRAY[?::uuid], now(), now(), '{}'::jsonb, false)", t.id()))
                .isInstanceOf(org.springframework.dao.DuplicateKeyException.class);
    }
}
