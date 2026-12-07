package com.nabd.hms.specialty;

import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.platform.entitlements.PlanEntitlements;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CLN-048: procedure catalogue, package template from an item, sessions (consent gate, settings, package redemption, next due,
 * Fitzpatrick fluence warning). Also CLN-042 rule 1: the plan gate on a DERM write and the derm timeline read stay as built.
 */
@SuppressWarnings({"unchecked", "rawtypes"})
class Cln048ProcedureSessionsApiTest extends ApiTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger((int) (System.nanoTime() % 300_000) + 600_000);
    private static final String SIG = "<svg viewBox=\"0 0 600 200\"><path d=\"M10 10 L40 30 L70 50 L100 50 L130 60 L160 70 L200 80\"/>"
            + "<path d=\"M300 20 L310 30 L320 40 L330 45\"/></svg>";

    @Autowired
    private PlanEntitlements planEntitlements;
    @Autowired
    private java.util.List<com.nabd.hms.shared.events.consumer.EventConsumer> consumers;
    @Autowired
    private com.nabd.hms.messaging.NotificationService notifications;
    @Autowired
    private tools.jackson.databind.ObjectMapper mapper;

    private record Clinic(SeededTenant t, SeededStaff owner, String ownerToken, SeededStaff doctor, String doctorToken, String patientId, String visitId) {
    }

    private String phone() {
        return "+9194" + (10000000 + SEQ.incrementAndGet());
    }

    /** Owner (all modules, nursing and billing included) + a dermatologist, one patient checked in; PEEL and LASER charges exist. */
    private Clinic clinic() {
        SeededTenant t = seedTenant();
        SeededStaff owner = seedStaff(t, seedFullAccessRole(t.id()), "o" + SEQ.incrementAndGet() + "@c48.test", phone(), false);
        UUID role = seedRole(t.id(), "Doctor", false, new ModuleGrant("queue", true, true, true, false, false, false, false),
                new ModuleGrant("clinical", true, true, true, false, false, false, false),
                new ModuleGrant("patients", true, false, false, false, false, false, false));
        SeededStaff doctor = seedStaff(t, role, "d" + SEQ.incrementAndGet() + "@c48.test", phone(), false);
        inTenantTx(t.id(), () -> {
            jdbc.update("UPDATE staff SET is_clinician = true WHERE id = ?", doctor.id());
            jdbc.update("INSERT INTO charge_catalogue (tenant_id, code, name, category, base_amount, tax_rate_percent) VALUES (?,?,?,?,?,?)",
                    t.id(), "PEEL", "Glycolic peel 35%", "Cosmetic", 1000, 18);
            jdbc.update("INSERT INTO charge_catalogue (tenant_id, code, name, category, base_amount, tax_rate_percent) VALUES (?,?,?,?,?,?)",
                    t.id(), "LASER", "Laser session", "Cosmetic", 4000, 18);
        });
        String ownerToken = loginAndGetAccessToken(owner);
        assertThat(exchange("/v1/staff/" + doctor.id() + "/specialty-profiles", HttpMethod.PUT,
                authedJsonBody(ownerToken, Map.of("primary", "DERM")), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        String patientId = (String) exchange("/v1/patients", HttpMethod.POST, authedJsonBody(ownerToken, Map.of(
                "name", "C48 Patient", "phone", phone(), "dob", "1990-01-01", "gender", "female")), Map.class).getBody().get("id");
        String visitId = (String) exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(ownerToken, Map.of(
                "patientId", patientId, "doctorId", doctor.id().toString())), Map.class).getBody().get("id");
        return new Clinic(t, owner, ownerToken, doctor, loginAndGetAccessToken(doctor), patientId, visitId);
    }

    private ResponseEntity<Map> saveItem(Clinic c, String name, String code, String kind, Map<String, Object> extra) {
        Map<String, Object> body = new HashMap<>(Map.of("name", name, "chargeCode", code, "kind", kind));
        body.putAll(extra);
        return exchange("/v1/specialty/procedures", HttpMethod.POST, authedJsonBody(c.ownerToken(), body), Map.class);
    }

    private String order(Clinic c, String code) {
        ResponseEntity<Map> o = exchange("/v1/nursing/procedure-orders", HttpMethod.POST, authedJsonBody(c.ownerToken(), Map.of(
                "queueEntryId", c.visitId(), "chargeCode", code)), Map.class);
        assertThat(o.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return (String) o.getBody().get("id");
    }

    /** The clinic's own consent form for the code, signed by the patient on the order. */
    private void consent(Clinic c, String code, String orderId) {
        Map<?, ?> t = exchange("/v1/nursing/consent-templates", HttpMethod.POST, authedJsonBody(c.ownerToken(), Map.of(
                "chargeCode", code, "lang", "en", "title", code + " consent", "bodyHtml", "<p>clinic wording</p>")), Map.class).getBody();
        Map<String, Object> body = Map.of("templateId", t.get("id"), "templateVersion", t.get("version"),
                "signer", Map.of("kind", "patient", "name", "C48 Patient"), "signatureSvg", SIG, "witnessStaffId", c.owner().id().toString(), "lang", "en");
        assertThat(exchange("/v1/nursing/procedure-orders/" + orderId + "/consent", HttpMethod.POST, authedJsonBody(c.ownerToken(), body), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.CREATED);
    }

    private ResponseEntity<Map> session(Clinic c, String procedureId, Map<String, Object> settings, Map<String, Object> extra) {
        Map<String, Object> body = new HashMap<>(Map.of("queueEntryId", c.visitId(), "procedureId", procedureId, "settings", settings, "reactionGrade", 1));
        body.putAll(extra);
        return exchange("/v1/specialty/sessions", HttpMethod.POST, authedJsonBody(c.doctorToken(), body), Map.class);
    }

    private static final Map<String, Object> PEEL = Map.of("peelType", "Glycolic", "concentrationPercent", 35, "contactTimeMinutes", 3);

    private int count(Clinic c, String sql) {
        return inTenantTx(c.t().id(), () -> jdbc.queryForObject(sql, Integer.class));
    }

    @Test
    void ac_catalogue_savedOnceWithMatchedConsentAndPackageTemplateOnItsChargeCode() {
        Clinic c = clinic();
        ResponseEntity<Map> saved = saveItem(c, "Glycolic peel 35%", "PEEL", "peel", Map.of("preCare", "pre", "postCare", "post"));
        assertThat(saved.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        String id = (String) saved.getBody().get("id");
        assertThat(saveItem(c, "Glycolic peel 35%", "PEEL", "peel", Map.of("postCare", "post v2")).getBody().get("id")).isEqualTo(id); // same item, edited
        assertThat(count(c, "SELECT count(*) FROM procedure_catalogue")).isEqualTo(1);
        assertThat(saveItem(c, "Ghost", "NOPE", "peel", Map.of()).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        // the doctor can read the catalogue but not write it (clinical:approve)
        assertThat(exchange("/v1/specialty/procedures", HttpMethod.POST, authedJsonBody(c.doctorToken(), Map.of("name", "X", "chargeCode", "PEEL", "kind", "peel")),
                Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

        Map<String, Object> list = exchange("/v1/specialty/procedures?profile=DERM", HttpMethod.GET, authed(c.doctorToken()), Map.class).getBody();
        Map<String, Object> item = ((List<Map<String, Object>>) list.get("items")).get(0);
        assertThat(item).containsEntry("chargeCode", "PEEL").containsEntry("postCare", "post v2").containsEntry("sessionFieldSetId", "derm_peel_session");
        assertThat(item.get("consentTemplateId")).as("only a starter placeholder exists: no matched clinic form yet").isNull();
        consent(c, "PEEL", order(c, "PEEL"));
        item = ((List<Map<String, Object>>) exchange("/v1/specialty/procedures", HttpMethod.GET, authed(c.doctorToken()), Map.class).getBody().get("items")).get(0);
        assertThat(item.get("consentTemplateId")).as("the clinic's form for the charge code is the item's consent").isNotNull();
        assertThat(exchange("/v1/specialty/procedures?profile=GP", HttpMethod.GET, authed(c.doctorToken()), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

        // 6-session package from the item: its component uses the charge code's price-list head
        ResponseEntity<Map> tpl = exchange("/v1/specialty/procedures/" + id + "/package-template", HttpMethod.POST, authedJsonBody(c.ownerToken(),
                Map.of("sessions", 6, "unitListPrice", 1000, "price", 5400, "validityDays", 180)), Map.class);
        assertThat(tpl.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(count(c, "SELECT count(*) FROM package_items pi JOIN charge_catalogue cc ON cc.id = pi.charge_catalogue_id WHERE cc.code = 'PEEL' AND pi.quantity = 6"))
                .isEqualTo(1);
    }

    @Test
    void ac_session_blockedWithoutConsent_thenRecordedWithNextDueAndRedeemsThePackage() {
        Clinic c = clinic();
        String procId = (String) saveItem(c, "Glycolic peel 35%", "PEEL", "peel", Map.of("postCare", "post")).getBody().get("id");
        String pkg = (String) exchange("/v1/specialty/procedures/" + procId + "/package-template", HttpMethod.POST, authedJsonBody(c.ownerToken(),
                Map.of("sessions", 2, "unitListPrice", 1000, "price", 1800, "validityDays", 90)), Map.class).getBody().get("packageId");
        assertThat(exchange("/v1/packages/" + pkg + "/activate", HttpMethod.POST, authed(c.ownerToken()), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<String, Object> sold = exchange("/v1/packages/sell", HttpMethod.POST, authedJsonBody(c.ownerToken(), Map.of(
                "patientId", c.patientId(), "packageId", pkg, "paymentMethod", "upi")), Map.class).getBody();
        String itemId = (String) ((List<Map<String, Object>>) sold.get("items")).get(0).get("id");

        // no procedure order at all, then an order without consent: both refused, nothing written
        assertThat(session(c, procId, PEEL, Map.of()).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        String orderId = order(c, "PEEL");
        ResponseEntity<Map> blocked = session(c, procId, PEEL, Map.of("packageInstanceItemId", itemId));
        assertThat(blocked.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(blocked.getBody().get("type")).asString().contains("CONSENT_REQUIRED");
        assertThat(count(c, "SELECT count(*) FROM procedure_sessions")).isZero();
        assertThat(count(c, "SELECT quantity_consumed FROM package_instance_items")).isZero();

        consent(c, "PEEL", orderId);
        // settings are checked against the item's field set
        ResponseEntity<Map> bad = session(c, procId, Map.of("peelType", "Glycolic", "concentrationPercent", 350), Map.of());
        assertThat(bad.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(bad.getBody()).containsEntry("code", "SETTINGS_INVALID");
        assertThat(session(c, procId, PEEL, Map.of("reactionGrade", 9)).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);

        ResponseEntity<Map> ok = session(c, procId, PEEL, Map.of("packageInstanceItemId", itemId, "nextDueInDays", 28));
        assertThat(ok.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(count(c, "SELECT quantity_consumed FROM package_instance_items")).isEqualTo(1);
        assertThat(count(c, "SELECT count(*) FROM procedure_orders WHERE status = 'completed'")).isEqualTo(1);
        assertThat(count(c, "SELECT count(*) FROM outbox_events WHERE event_type = 'specialty.session.completed.v1'")).isEqualTo(1);
        assertThat(count(c, "SELECT count(*) FROM audit_log WHERE action = 'specialty_session.recorded'")).isEqualTo(1);
        // the event never carries settings or care text
        assertThat(inTenantTx(c.t().id(), () -> jdbc.queryForObject(
                "SELECT payload::text FROM outbox_events WHERE event_type = 'specialty.session.completed.v1'", String.class))).doesNotContain("Glycolic", "post");

        Map<String, Object> history = exchange("/v1/specialty/patients/" + c.patientId() + "/sessions", HttpMethod.GET, authed(c.doctorToken()), Map.class).getBody();
        Map<String, Object> row = ((List<Map<String, Object>>) history.get("items")).get(0);
        assertThat(row).containsEntry("procedureName", "Glycolic peel 35%").containsEntry("reactionGrade", 1);
        assertThat(row.get("nextDueOn").toString()).hasSize(10);
        assertThat(LocalDate.parse(row.get("nextDueOn").toString())).isBetween(LocalDate.now().plusDays(26), LocalDate.now().plusDays(29));
        // the same order cannot complete twice: a second session needs a new order and consent
        assertThat(session(c, procId, PEEL, Map.of()).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void ac_fluenceAboveTheClinicsCeilingForTheFitzpatrickTypeNeedsAReason() {
        Clinic c = clinic();
        String procId = (String) saveItem(c, "Laser rejuvenation", "LASER", "laser", Map.of("fluenceLimits", Map.of("V", 10.0))).getBody().get("id");
        assertThat(exchange("/v1/specialty/patients/" + c.patientId() + "/attributes/fitzpatrick", HttpMethod.PUT,
                authedJsonBody(c.doctorToken(), Map.of("version", 1, "value", "V")), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        consent(c, "LASER", order(c, "LASER"));
        Map<String, Object> high = Map.of("laserDevice", "Nd:YAG", "wavelengthNm", 1064, "fluenceJcm2", 14.5, "spotSizeMm", 8, "passes", 2);

        ResponseEntity<Map> warned = session(c, procId, high, Map.of());
        assertThat(warned.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(warned.getBody()).containsEntry("code", "FLUENCE_ABOVE_THRESHOLD").containsEntry("fitzpatrick", "V");
        assertThat(count(c, "SELECT count(*) FROM procedure_sessions")).isZero();
        assertThat(count(c, "SELECT count(*) FROM procedure_orders WHERE status = 'completed'")).as("a refused save leaves the order open").isZero();

        ResponseEntity<Map> saved = session(c, procId, high, Map.of("warningReason", "Test patch tolerated at this fluence last visit"));
        assertThat(saved.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT warning_reason FROM procedure_sessions", String.class))).contains("Test patch");
        assertThat(count(c, "SELECT count(*) FROM audit_log WHERE action = 'specialty_session.recorded' AND after::text LIKE '%fluence above clinic limit%'")).isEqualTo(1);
    }

    @Test
    void ac_noPlanNoWrite_butTheCatalogueAndHistoryStayReadable() {
        Clinic c = clinic();
        String procId = (String) saveItem(c, "Glycolic peel 35%", "PEEL", "peel", Map.of()).getBody().get("id");
        String op = platformLoginAndGetAccessToken(seedOperator("sa-" + UUID.randomUUID() + "@nabd.internal", "super_admin", false));
        ResponseEntity<Map> plan = exchange("/v1/platform/plans", HttpMethod.POST, authedJsonBody(op, Map.of(
                "code", "c48-" + UUID.randomUUID(), "name", "P", "monthlyPriceCents", 100000, "currency", "INR",
                "active", true, "modules", List.of("billing", "specialty_gp"), "limits", Map.of("seats", 20, "branches", 2))), Map.class);
        assertThat(exchange("/v1/platform/billing/subscriptions/" + c.t().id(), HttpMethod.POST, authedJsonBody(op, Map.of("planId",
                plan.getBody().get("id"), "mrrCents", 100000, "renewalDate", LocalDate.now().plusDays(30).toString())), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        planEntitlements.evict(c.t().id());

        ResponseEntity<Map> refused = session(c, procId, PEEL, Map.of());
        assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(refused.getBody()).containsEntry("code", "ENTITLEMENT_EXPIRED");
        assertThat(saveItem(c, "New", "PEEL", "peel", Map.of()).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        // CLN-042 rule 1: the derm photo timeline write is plan-gated the same way, the read is not
        assertThat(exchange("/v1/specialty/derm/patients/" + c.patientId() + "/photo-consent", HttpMethod.POST, authedJsonBody(c.doctorToken(),
                Map.of("scope", "record_only", "signerKind", "patient")), Map.class).getBody()).containsEntry("code", "ENTITLEMENT_EXPIRED");
        assertThat(exchange("/v1/specialty/derm/patients/" + c.patientId() + "/photos", HttpMethod.GET, authed(c.doctorToken()), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(exchange("/v1/specialty/procedures", HttpMethod.GET, authed(c.doctorToken()), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void ac_anotherClinicCannotSeeOrUseThisClinicsItemsOrVisits() {
        Clinic c = clinic();
        Clinic other = clinic();
        String procId = (String) saveItem(c, "Glycolic peel 35%", "PEEL", "peel", Map.of()).getBody().get("id");
        assertThat(((List) exchange("/v1/specialty/procedures", HttpMethod.GET, authed(other.doctorToken()), Map.class).getBody().get("items"))).isEmpty();
        assertThat(session(other, procId, PEEL, Map.of()).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(exchange("/v1/specialty/sessions", HttpMethod.POST, authedJsonBody(other.doctorToken(), Map.of("queueEntryId", c.visitId(), "procedureId", procId,
                "settings", PEEL, "reactionGrade", 1)), Map.class).getStatusCode().is2xxSuccessful()).isFalse();
    }

    @Test
    void ac_postCare_completedSessionSendsAPhiFreeSecureLink_onceAndOnlyWithPostCareText() {
        Clinic c = clinic();
        inTenantTx(c.t().id(), () -> jdbc.update("INSERT INTO whatsapp_templates (tenant_id, name, meta_name, language, category, header_text, body, param_count, status) "
                + "VALUES (?, 'secure_link', ?, 'en', 'UTILITY', 'Clinic', 'Hello {{1}}, open {{2}}', 2, 'approved')", c.t().id(), "m_" + UUID.randomUUID().toString().replace("-", "")));
        inTenantTx(c.t().id(), () -> {
            for (String type : List.of("data_processing", "messaging")) {
                jdbc.update("INSERT INTO consents (tenant_id, patient_id, consent_type) SELECT ?, ?::uuid, ? WHERE NOT EXISTS "
                        + "(SELECT 1 FROM consents WHERE patient_id = ?::uuid AND consent_type = ? AND withdrawn_at IS NULL)", c.t().id(), c.patientId(), type, c.patientId(), type);
            }
        });
        String procId = (String) saveItem(c, "Glycolic peel 35%", "PEEL", "peel", Map.of("postCare", "CLINIC-POSTCARE-WORDING")).getBody().get("id");
        consent(c, "PEEL", order(c, "PEEL"));
        String sessionId = (String) session(c, procId, PEEL, Map.of()).getBody().get("sessionId");
        Map<String, Object> data = Map.of("sessionId", sessionId, "procedureId", procId, "hasPostCare", true);
        for (int i = 0; i < 2; i++) { // redelivery changes nothing
            inTenantTx(c.t().id(), () -> consumers.stream().filter(x -> x.group().equals("care-procedure-post-care")).findFirst().orElseThrow()
                    .handle(new com.nabd.hms.shared.events.consumer.EventConsumer.Event("ev:in:x", "1-0", UUID.randomUUID().toString(),
                            "specialty.session.completed.v1", c.t().id(), null, 1, mapper.valueToTree(data))));
        }
        assertThat(count(c, "SELECT count(*) FROM notification_requests WHERE purpose = 'secure_link'")).isEqualTo(1);
        UUID req = inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT id FROM notification_requests WHERE purpose = 'secure_link'", UUID.class));
        List<String> params = notifications.claim(req).params();
        assertThat(params).hasSize(2);
        assertThat(params.get(1)).contains("/l/").doesNotContain("CLINIC-POSTCARE-WORDING").doesNotContain("Glycolic");
        assertThat(count(c, "SELECT count(*) FROM secure_links WHERE document_type = 'document'")).isEqualTo(1);
    }

    @Test
    void ac_postCare_noTextNoMessage() {
        Clinic c = clinic();
        inTenantTx(c.t().id(), () -> jdbc.update("INSERT INTO whatsapp_templates (tenant_id, name, meta_name, language, category, header_text, body, param_count, status) "
                + "VALUES (?, 'secure_link', ?, 'en', 'UTILITY', 'Clinic', 'Hello {{1}}, open {{2}}', 2, 'approved')", c.t().id(), "m_" + UUID.randomUUID().toString().replace("-", "")));
        String procId = (String) saveItem(c, "Plain peel", "PEEL", "peel", Map.of()).getBody().get("id");
        consent(c, "PEEL", order(c, "PEEL"));
        String sessionId = (String) session(c, procId, PEEL, Map.of()).getBody().get("sessionId");
        inTenantTx(c.t().id(), () -> consumers.stream().filter(x -> x.group().equals("care-procedure-post-care")).findFirst().orElseThrow()
                .handle(new com.nabd.hms.shared.events.consumer.EventConsumer.Event("ev:in:x", "1-0", UUID.randomUUID().toString(),
                        "specialty.session.completed.v1", c.t().id(), null, 1, mapper.valueToTree(Map.of("sessionId", sessionId)))));
        assertThat(count(c, "SELECT count(*) FROM notification_requests")).isZero();
    }
}
