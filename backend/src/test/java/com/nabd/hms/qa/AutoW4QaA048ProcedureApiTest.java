package com.nabd.hms.qa;

import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** Wave 4 QA-A, CLN-048: derm procedure catalogue and sessions, probed beyond the engineer's own test. */
@SuppressWarnings({"unchecked", "rawtypes"})
class AutoW4QaA048ProcedureApiTest extends ApiTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger((int) (System.nanoTime() % 300_000) + 100_000);
    private static final String SIG = "<svg viewBox=\"0 0 600 200\"><path d=\"M10 10 L40 30 L70 50 L100 50 L130 60 L160 70 L200 80\"/>"
            + "<path d=\"M300 20 L310 30 L320 40 L330 45\"/></svg>";
    private static final Map<String, Object> PEEL = Map.of("peelType", "Glycolic", "concentrationPercent", 35, "contactTimeMinutes", 3);

    private record Clinic(SeededTenant t, SeededStaff owner, String ownerToken, SeededStaff doctor, String doctorToken, String patientId, String visitId) {}

    private String phone() {
        return "+9194" + (10000000 + SEQ.incrementAndGet());
    }

    private Clinic clinic() {
        SeededTenant t = seedTenant();
        SeededStaff owner = seedStaff(t, seedFullAccessRole(t.id()), "o" + SEQ.incrementAndGet() + "@w4q48.test", phone(), false);
        UUID role = seedRole(t.id(), "Doctor", false, new ModuleGrant("queue", true, true, true, false, false, false, false),
                new ModuleGrant("clinical", true, true, true, false, false, false, false), new ModuleGrant("patients", true, false, false, false, false, false, false));
        SeededStaff doctor = seedStaff(t, role, "d" + SEQ.incrementAndGet() + "@w4q48.test", phone(), false);
        inTenantTx(t.id(), () -> {
            jdbc.update("UPDATE staff SET is_clinician = true WHERE id = ?", doctor.id());
            jdbc.update("INSERT INTO charge_catalogue (tenant_id, code, name, category, base_amount, tax_rate_percent) VALUES (?,?,?,?,?,?)", t.id(), "PEEL", "Glycolic peel 35%", "Cosmetic", 1000, 18);
            jdbc.update("INSERT INTO charge_catalogue (tenant_id, code, name, category, base_amount, tax_rate_percent) VALUES (?,?,?,?,?,?)", t.id(), "LASER", "Laser session", "Cosmetic", 4000, 18);
        });
        String ownerToken = loginAndGetAccessToken(owner);
        assertThat(exchange("/v1/staff/" + doctor.id() + "/specialty-profiles", HttpMethod.PUT, authedJsonBody(ownerToken, Map.of("primary", "DERM")), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        String patientId = (String) exchange("/v1/patients", HttpMethod.POST, authedJsonBody(ownerToken, Map.of("name", "W4q Patient", "phone", phone(), "dob", "1990-01-01", "gender", "female")), Map.class).getBody().get("id");
        String visitId = (String) exchange("/v1/queue/check-in", HttpMethod.POST, authedJsonBody(ownerToken, Map.of("patientId", patientId, "doctorId", doctor.id().toString())), Map.class).getBody().get("id");
        return new Clinic(t, owner, ownerToken, doctor, loginAndGetAccessToken(doctor), patientId, visitId);
    }

    private ResponseEntity<Map> saveItem(Clinic c, Map<String, Object> body) {
        return exchange("/v1/specialty/procedures", HttpMethod.POST, authedJsonBody(c.ownerToken(), body), Map.class);
    }

    private String item(Clinic c, String name, String code, String kind, Map<String, Object> extra) {
        Map<String, Object> body = new HashMap<>(Map.of("name", name, "chargeCode", code, "kind", kind));
        body.putAll(extra);
        ResponseEntity<Map> r = saveItem(c, body);
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        return (String) r.getBody().get("id");
    }

    private String order(Clinic c, String visit, String code) {
        ResponseEntity<Map> o = exchange("/v1/nursing/procedure-orders", HttpMethod.POST, authedJsonBody(c.ownerToken(), Map.of("queueEntryId", visit, "chargeCode", code)), Map.class);
        assertThat(o.getStatusCode()).as("%s", o.getBody()).isEqualTo(HttpStatus.CREATED);
        return (String) o.getBody().get("id");
    }

    private void consent(Clinic c, String code, String orderId) {
        Map<?, ?> t = exchange("/v1/nursing/consent-templates", HttpMethod.POST, authedJsonBody(c.ownerToken(), Map.of("chargeCode", code, "lang", "en", "title", code + " consent", "bodyHtml", "<p>clinic wording</p>")), Map.class).getBody();
        Map<String, Object> body = Map.of("templateId", t.get("id"), "templateVersion", t.get("version"), "signer", Map.of("kind", "patient", "name", "W4q Patient"), "signatureSvg", SIG, "witnessStaffId", c.owner().id().toString(), "lang", "en");
        assertThat(exchange("/v1/nursing/procedure-orders/" + orderId + "/consent", HttpMethod.POST, authedJsonBody(c.ownerToken(), body), Map.class).getStatusCode()).isEqualTo(HttpStatus.CREATED);
    }

    private ResponseEntity<Map> session(Clinic c, String visit, String procedureId, Object settings, Map<String, Object> extra) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("queueEntryId", visit);
        body.put("procedureId", procedureId);
        body.put("settings", settings);
        body.put("reactionGrade", 1);
        body.putAll(extra);
        return exchange("/v1/specialty/sessions", HttpMethod.POST, authedJsonBody(c.doctorToken(), body), Map.class);
    }

    private int count(Clinic c, String sql) {
        return inTenantTx(c.t().id(), () -> jdbc.queryForObject(sql, Integer.class));
    }

    private void assertClientError(ResponseEntity<Map> r, String what) {
        assertThat(r.getStatusCode().is4xxClientError()).as(what + " -> " + r.getStatusCode() + " " + r.getBody()).isTrue();
    }

    @Test
    void t48_02_permissionAbsent_noDermViewNoApproveNoPackagesCreate() {
        Clinic c = clinic();
        String proc = item(c, "Glycolic peel 35%", "PEEL", "peel", Map.of());
        UUID nurseRole = seedRole(c.t().id(), "Nurse", false, new ModuleGrant("nursing", true, true, true, false, false, false, false), new ModuleGrant("queue", true, true, true, false, false, false, false));
        String nurse = loginAndGetAccessToken(seedStaff(c.t(), nurseRole, "n@w4q48.test", phone(), false));
        assertThat(exchange("/v1/specialty/procedures", HttpMethod.GET, authed(nurse), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/specialty/patients/" + c.patientId() + "/sessions", HttpMethod.GET, authed(nurse), Map.class).getStatusCode().is2xxSuccessful()).isFalse();
        assertThat(exchange("/v1/specialty/procedures", HttpMethod.POST, authedJsonBody(nurse, Map.of("name", "X", "chargeCode", "PEEL", "kind", "peel")), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/specialty/procedures/" + proc + "/package-template", HttpMethod.POST, authedJsonBody(c.doctorToken(), Map.of("sessions", 2, "unitListPrice", 1, "price", 1, "validityDays", 10)), Map.class).getStatusCode()).as("doctor has no packages:create").isEqualTo(HttpStatus.FORBIDDEN);
        ResponseEntity<Map> s = exchange("/v1/specialty/sessions", HttpMethod.POST, authedJsonBody(nurse, Map.of("queueEntryId", c.visitId(), "procedureId", proc, "settings", PEEL, "reactionGrade", 1)), Map.class);
        assertClientError(s, "nurse without specialty_derm:edit records a session");
        assertThat(s.getStatusCode().is2xxSuccessful()).isFalse();
        assertThat(count(c, "SELECT count(*) FROM procedure_sessions")).isZero();
        assertThat(exchange("/v1/specialty/procedures", HttpMethod.GET, new org.springframework.http.HttpEntity<>(new org.springframework.http.HttpHeaders()), Map.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void t48_03_catalogueValidationNeverReaches500() {
        Clinic c = clinic();
        String longName = "n".repeat(121);
        List<Map<String, Object>> bad = List.of(
                Map.of("name", "", "chargeCode", "PEEL", "kind", "peel"),
                Map.of("name", "   ", "chargeCode", "PEEL", "kind", "peel"),
                Map.of("name", longName, "chargeCode", "PEEL", "kind", "peel"),
                Map.of("name", "A", "chargeCode", "PEEL", "kind", "botox"),
                Map.of("name", "A", "chargeCode", "PEEL", "kind", "peel", "profile", "D3"),
                Map.of("name", "A", "chargeCode", "PEEL", "kind", "peel", "preCare", "x".repeat(5001)),
                Map.of("name", "A", "chargeCode", "c".repeat(65), "kind", "peel"),
                Map.of("name", "A", "chargeCode", "PEEL", "kind", "laser", "fluenceLimits", Map.of("VII", 5.0)),
                Map.of("name", "A", "chargeCode", "PEEL", "kind", "laser", "fluenceLimits", Map.of("V", 0.0)),
                Map.of("name", "A", "chargeCode", "PEEL", "kind", "laser", "fluenceLimits", Map.of("V", -3.0)),
                Map.of("name", "A", "chargeCode", "PEEL", "kind", "laser", "profile", "NOPE"));
        for (Map<String, Object> b : bad) {
            ResponseEntity<Map> r = saveItem(c, b);
            assertClientError(r, "catalogue body " + b.keySet() + " " + b.get("kind") + " " + b.get("profile") + " " + b.get("fluenceLimits"));
        }
        assertThat(count(c, "SELECT count(*) FROM procedure_catalogue")).isZero();
        // names are trimmed: the same item with padding is the same item
        String id = item(c, "  Edge peel  ", "PEEL", "peel", Map.of());
        assertThat(item(c, "Edge peel", "PEEL", "peel", Map.of())).isEqualTo(id);
        // a limit with a fractional boundary is kept as given
        item(c, "Laser A", "LASER", "laser", Map.of("fluenceLimits", Map.of("V", 0.5, "I", 40.0)));
        // GET with a garbage profile
        assertClientError(exchange("/v1/specialty/procedures?profile=D3", HttpMethod.GET, authed(c.doctorToken()), Map.class), "profile D3");
        assertClientError(exchange("/v1/specialty/procedures?profile=ZZZ", HttpMethod.GET, authed(c.doctorToken()), Map.class), "profile ZZZ");
    }

    @Test
    void t48_04_sessionInputValidationNeverReaches500_andWritesNothing() {
        Clinic c = clinic();
        String peel = item(c, "Peel", "PEEL", "peel", Map.of());
        String laser = item(c, "Laser", "LASER", "laser", Map.of());
        consent(c, "PEEL", order(c, c.visitId(), "PEEL"));
        Map<String, Object> badSettings = Map.of("peelType", "Glycolic", "concentrationPercent", "35", "contactTimeMinutes", 3);
        List<Object[]> cases = List.of(
                new Object[]{"extra key", peel, Map.of("peelType", "G", "concentrationPercent", 35, "contactTimeMinutes", 3, "evil", 1), Map.of()},
                new Object[]{"string for number", peel, badSettings, Map.of()},
                new Object[]{"missing required", peel, Map.of("peelType", "G"), Map.of()},
                new Object[]{"empty settings", peel, Map.of(), Map.of()},
                new Object[]{"negative concentration", peel, Map.of("peelType", "G", "concentrationPercent", -1, "contactTimeMinutes", 3), Map.of()},
                new Object[]{"peelType 201 chars", peel, Map.of("peelType", "x".repeat(201), "concentrationPercent", 35, "contactTimeMinutes", 3), Map.of()},
                new Object[]{"null value", peel, mapWithNull(), Map.of()},
                new Object[]{"nested object", peel, Map.of("peelType", Map.of("a", 1), "concentrationPercent", 35, "contactTimeMinutes", 3), Map.of()},
                new Object[]{"laser passes 1.5", laser, Map.of("laserDevice", "d", "wavelengthNm", 1064, "fluenceJcm2", 5, "spotSizeMm", 5, "passes", 1.5), Map.of()},
                new Object[]{"laser passes 0", laser, Map.of("laserDevice", "d", "wavelengthNm", 1064, "fluenceJcm2", 5, "spotSizeMm", 5, "passes", 0), Map.of()},
                new Object[]{"laser negative fluence", laser, Map.of("laserDevice", "d", "wavelengthNm", 1064, "fluenceJcm2", -5, "spotSizeMm", 5, "passes", 1), Map.of()},
                new Object[]{"reaction -1", peel, PEEL, Map.of("reactionGrade", -1)},
                new Object[]{"reaction 5", peel, PEEL, Map.of("reactionGrade", 5)},
                new Object[]{"nextDue 0", peel, PEEL, Map.of("nextDueInDays", 0)},
                new Object[]{"nextDue 731", peel, PEEL, Map.of("nextDueInDays", 731)},
                new Object[]{"reason 501 chars", peel, PEEL, Map.of("warningReason", "r".repeat(501))},
                new Object[]{"settings is an array", peel, List.of(1, 2), Map.of()},
                new Object[]{"settings is a string", peel, "x", Map.of()},
                new Object[]{"settings null", peel, null, Map.of()},
                new Object[]{"procedure not a uuid", "not-a-uuid", PEEL, Map.of()},
                new Object[]{"unknown procedure", UUID.randomUUID().toString(), PEEL, Map.of()});
        for (Object[] k : cases) {
            ResponseEntity<Map> r = session(c, c.visitId(), (String) k[1], k[2], (Map<String, Object>) k[3]);
            assertClientError(r, (String) k[0]);
        }
        assertThat(session(c, c.visitId(), peel, PEEL, Map.of("photoId", "x")).getStatusCode().is5xxServerError()).isFalse();
        assertThat(count(c, "SELECT count(*) FROM procedure_sessions")).isZero();
        assertThat(count(c, "SELECT count(*) FROM procedure_orders WHERE status = 'completed'")).as("no refusal consumed the order").isZero();
        assertThat(count(c, "SELECT count(*) FROM outbox_events WHERE event_type = 'specialty.session.completed.v1'")).isZero();
    }

    private static Map<String, Object> mapWithNull() {
        Map<String, Object> m = new HashMap<>(PEEL);
        m.put("peelType", null);
        return m;
    }

    @Test
    void t48_05_fluenceBoundary_atCeilingSaves_justAboveNeedsReason_blankReasonDoesNot() {
        Clinic c = clinic();
        String laser = item(c, "Laser", "LASER", "laser", Map.of("fluenceLimits", Map.of("V", 10.0)));
        assertThat(exchange("/v1/specialty/patients/" + c.patientId() + "/attributes/fitzpatrick", HttpMethod.PUT, authedJsonBody(c.doctorToken(), Map.of("version", 1, "value", "V")), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        consent(c, "LASER", order(c, c.visitId(), "LASER"));
        Map<String, Object> over = Map.of("laserDevice", "d", "wavelengthNm", 1064, "fluenceJcm2", 10.01, "spotSizeMm", 5, "passes", 1);
        assertThat(session(c, c.visitId(), laser, over, Map.of()).getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(session(c, c.visitId(), laser, over, Map.of("warningReason", "   ")).getStatusCode()).as("blank reason").isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
        Map<String, Object> at = Map.of("laserDevice", "d", "wavelengthNm", 1064, "fluenceJcm2", 10.0, "spotSizeMm", 5, "passes", 1);
        ResponseEntity<Map> ok = session(c, c.visitId(), laser, at, Map.of("warningReason", "not needed"));
        assertThat(ok.getStatusCode()).as("%s", ok.getBody()).isEqualTo(HttpStatus.CREATED);
        assertThat(inTenantTx(c.t().id(), () -> jdbc.queryForList("SELECT warning_reason FROM procedure_sessions", String.class)).get(0)).as("a reason at or below the ceiling is not stored as a warning").isNull();
    }

    @Test
    void t48_06_replay_sameKeyOneSession_newKeySameOrderRefused() {
        Clinic c = clinic();
        String peel = item(c, "Peel", "PEEL", "peel", Map.of());
        String pkg = (String) exchange("/v1/specialty/procedures/" + peel + "/package-template", HttpMethod.POST, authedJsonBody(c.ownerToken(), Map.of("sessions", 3, "unitListPrice", 1000, "price", 2700, "validityDays", 90)), Map.class).getBody().get("packageId");
        exchange("/v1/packages/" + pkg + "/activate", HttpMethod.POST, authed(c.ownerToken()), Map.class);
        Map<String, Object> sold = exchange("/v1/packages/sell", HttpMethod.POST, authedJsonBody(c.ownerToken(), Map.of("patientId", c.patientId(), "packageId", pkg, "paymentMethod", "upi")), Map.class).getBody();
        String itemId = (String) ((List<Map<String, Object>>) sold.get("items")).get(0).get("id");
        consent(c, "PEEL", order(c, c.visitId(), "PEEL"));
        String key = UUID.randomUUID().toString();
        Map<String, Object> body = Map.of("queueEntryId", c.visitId(), "procedureId", peel, "settings", PEEL, "reactionGrade", 1, "packageInstanceItemId", itemId);
        ResponseEntity<Map> a = exchange("/v1/specialty/sessions", HttpMethod.POST, authedJsonBodyWithHeader(c.doctorToken(), "Idempotency-Key", key, body), Map.class);
        ResponseEntity<Map> b = exchange("/v1/specialty/sessions", HttpMethod.POST, authedJsonBodyWithHeader(c.doctorToken(), "Idempotency-Key", key, body), Map.class);
        assertThat(a.getStatusCode()).as("%s", a.getBody()).isEqualTo(HttpStatus.CREATED);
        assertThat(b.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(b.getBody().get("sessionId")).isEqualTo(a.getBody().get("sessionId"));
        assertThat(count(c, "SELECT count(*) FROM procedure_sessions")).isEqualTo(1);
        assertThat(count(c, "SELECT quantity_consumed FROM package_instance_items")).isEqualTo(1);
        assertThat(count(c, "SELECT count(*) FROM outbox_events WHERE event_type = 'specialty.session.completed.v1'")).isEqualTo(1);
        // a second send with a new key must not redeem or record again (order already completed)
        ResponseEntity<Map> c2 = exchange("/v1/specialty/sessions", HttpMethod.POST, authedJsonBodyWithHeader(c.doctorToken(), "Idempotency-Key", UUID.randomUUID().toString(), body), Map.class);
        assertThat(c2.getStatusCode().is2xxSuccessful()).as("%s", c2.getBody()).isFalse();
        assertThat(c2.getStatusCode().is5xxServerError()).isFalse();
        assertThat(count(c, "SELECT count(*) FROM procedure_sessions")).isEqualTo(1);
        assertThat(count(c, "SELECT quantity_consumed FROM package_instance_items")).isEqualTo(1);
    }

    @Test
    void t48_08_exhaustedPackageRefusesTheSecondSession_andLeavesItsOrderOpen() {
        Clinic c = clinic();
        String peel = item(c, "Peel", "PEEL", "peel", Map.of());
        String pkg = (String) exchange("/v1/specialty/procedures/" + peel + "/package-template", HttpMethod.POST, authedJsonBody(c.ownerToken(), Map.of("sessions", 1, "unitListPrice", 1000, "price", 900, "validityDays", 90)), Map.class).getBody().get("packageId");
        exchange("/v1/packages/" + pkg + "/activate", HttpMethod.POST, authed(c.ownerToken()), Map.class);
        Map<String, Object> sold = exchange("/v1/packages/sell", HttpMethod.POST, authedJsonBody(c.ownerToken(), Map.of("patientId", c.patientId(), "packageId", pkg, "paymentMethod", "upi")), Map.class).getBody();
        String itemId = (String) ((List<Map<String, Object>>) sold.get("items")).get(0).get("id");
        consent(c, "PEEL", order(c, c.visitId(), "PEEL"));
        assertThat(session(c, c.visitId(), peel, PEEL, Map.of("packageInstanceItemId", itemId)).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        String o2 = order(c, c.visitId(), "PEEL");
        consent(c, "PEEL", o2);
        ResponseEntity<Map> second = session(c, c.visitId(), peel, PEEL, Map.of("packageInstanceItemId", itemId));
        assertThat(second.getStatusCode().is2xxSuccessful()).as("exhausted package redeemed again: %s", second.getBody()).isFalse();
        assertThat(second.getStatusCode().is5xxServerError()).as("%s", second.getBody()).isFalse();
        assertThat(count(c, "SELECT count(*) FROM procedure_sessions")).isEqualTo(1);
        assertThat(count(c, "SELECT quantity_consumed FROM package_instance_items")).isEqualTo(1);
        assertThat(count(c, "SELECT count(*) FROM procedure_orders WHERE status = 'completed'")).as("the failed second session did not complete its order").isEqualTo(1);
        // the same order works once the clinic sells another package or records it one-off
        assertThat(session(c, c.visitId(), peel, PEEL, Map.of()).getStatusCode()).isEqualTo(HttpStatus.CREATED);
    }

    @Test
    void t48_09_photoAndPackageItemMustBelongToThisPatient() {
        Clinic c = clinic();
        String peel = item(c, "Peel", "PEEL", "peel", Map.of());
        consent(c, "PEEL", order(c, c.visitId(), "PEEL"));
        assertThat(session(c, c.visitId(), peel, PEEL, Map.of("photoId", UUID.randomUUID().toString())).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(session(c, c.visitId(), peel, PEEL, Map.of("packageInstanceItemId", UUID.randomUUID().toString())).getStatusCode().is2xxSuccessful()).isFalse();

        // a package item sold to ANOTHER patient of the same clinic
        String other = (String) exchange("/v1/patients", HttpMethod.POST, authedJsonBody(c.ownerToken(), Map.of("name", "Other P", "phone", phone(), "dob", "1991-01-01", "gender", "male")), Map.class).getBody().get("id");
        String pkg = (String) exchange("/v1/specialty/procedures/" + peel + "/package-template", HttpMethod.POST, authedJsonBody(c.ownerToken(), Map.of("sessions", 2, "unitListPrice", 1000, "price", 1800, "validityDays", 90)), Map.class).getBody().get("packageId");
        exchange("/v1/packages/" + pkg + "/activate", HttpMethod.POST, authed(c.ownerToken()), Map.class);
        Map<String, Object> sold = exchange("/v1/packages/sell", HttpMethod.POST, authedJsonBody(c.ownerToken(), Map.of("patientId", other, "packageId", pkg, "paymentMethod", "upi")), Map.class).getBody();
        String foreign = (String) ((List<Map<String, Object>>) sold.get("items")).get(0).get("id");
        ResponseEntity<Map> r = session(c, c.visitId(), peel, PEEL, Map.of("packageInstanceItemId", foreign));
        assertThat(r.getStatusCode().is2xxSuccessful()).as("redeemed another patient's package: %s", r.getBody()).isFalse();
        assertThat(count(c, "SELECT quantity_consumed FROM package_instance_items")).isZero();

        // another clinic's package item
        Clinic o = clinic();
        String oPeel = item(o, "Peel", "PEEL", "peel", Map.of());
        String oPkg = (String) exchange("/v1/specialty/procedures/" + oPeel + "/package-template", HttpMethod.POST, authedJsonBody(o.ownerToken(), Map.of("sessions", 2, "unitListPrice", 1000, "price", 1800, "validityDays", 90)), Map.class).getBody().get("packageId");
        exchange("/v1/packages/" + oPkg + "/activate", HttpMethod.POST, authed(o.ownerToken()), Map.class);
        Map<String, Object> oSold = exchange("/v1/packages/sell", HttpMethod.POST, authedJsonBody(o.ownerToken(), Map.of("patientId", o.patientId(), "packageId", oPkg, "paymentMethod", "upi")), Map.class).getBody();
        String oItem = (String) ((List<Map<String, Object>>) oSold.get("items")).get(0).get("id");
        ResponseEntity<Map> x = session(c, c.visitId(), peel, PEEL, Map.of("packageInstanceItemId", oItem));
        assertThat(x.getStatusCode().is2xxSuccessful()).as("%s", x.getBody()).isFalse();
        assertThat(x.getStatusCode().is5xxServerError()).isFalse();
        assertThat(count(o, "SELECT quantity_consumed FROM package_instance_items")).isZero();
    }

    @Test
    void t48_10_crossTenant_historyTemplatesAndVisitsStayInsideTheClinic() {
        Clinic c = clinic();
        Clinic o = clinic();
        String peel = item(c, "Peel", "PEEL", "peel", Map.of());
        consent(c, "PEEL", order(c, c.visitId(), "PEEL"));
        assertThat(session(c, c.visitId(), peel, PEEL, Map.of()).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        ResponseEntity<Map> hist = exchange("/v1/specialty/patients/" + c.patientId() + "/sessions", HttpMethod.GET, authed(o.doctorToken()), Map.class);
        if (hist.getStatusCode().is2xxSuccessful()) assertThat((List) hist.getBody().get("items")).as("another clinic reads this patient's sessions").isEmpty();
        assertThat(exchange("/v1/specialty/procedures/" + peel + "/package-template", HttpMethod.POST, authedJsonBody(o.ownerToken(), Map.of("sessions", 2, "unitListPrice", 1, "price", 1, "validityDays", 5)), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(count(c, "SELECT count(*) FROM packages")).as("no template created through the foreign item").isZero();
        assertThat(((List) exchange("/v1/specialty/procedures", HttpMethod.GET, authed(o.doctorToken()), Map.class).getBody().get("items"))).isEmpty();
        assertClientError(exchange("/v1/specialty/sessions", HttpMethod.POST, authedJsonBody(o.doctorToken(), Map.of("queueEntryId", c.visitId(), "procedureId", peel, "settings", PEEL, "reactionGrade", 1)), Map.class), "foreign visit and procedure");
        // the other clinic's catalogue does not collide on the same name and code
        assertThat(item(o, "Peel", "PEEL", "peel", Map.of())).isNotEqualTo(peel);
    }

    @Test
    void t48_11_eventCarriesNoPatientIdentityNoSettingsNoCareText() {
        Clinic c = clinic();
        String peel = item(c, "Peel", "PEEL", "peel", Map.of("postCare", "SECRETCARETEXT"));
        consent(c, "PEEL", order(c, c.visitId(), "PEEL"));
        assertThat(session(c, c.visitId(), peel, PEEL, Map.of()).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        String payload = inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT payload::text FROM outbox_events WHERE event_type = 'specialty.session.completed.v1'", String.class));
        assertThat(payload).doesNotContain(c.patientId(), "W4q", "Glycolic", "SECRETCARETEXT", c.visitId(), "+9194");
        assertThat(payload).contains("patientRef").contains(peel);
        String audit = inTenantTx(c.t().id(), () -> jdbc.queryForObject("SELECT after::text FROM audit_log WHERE action = 'specialty_session.recorded'", String.class));
        assertThat(audit).doesNotContain("W4q", c.patientId(), "+9194");
    }

    @Test
    void t48_12_packageTemplateBounds() {
        Clinic c = clinic();
        String peel = item(c, "Peel", "PEEL", "peel", Map.of());
        List<Map<String, Object>> bad = List.of(
                Map.of("sessions", 0, "unitListPrice", 1000, "price", 900, "validityDays", 90),
                Map.of("sessions", 61, "unitListPrice", 1000, "price", 900, "validityDays", 90),
                Map.of("sessions", 2, "unitListPrice", -1, "price", 900, "validityDays", 90),
                Map.of("sessions", 2, "unitListPrice", 1000, "price", -1, "validityDays", 90),
                Map.of("sessions", 2, "unitListPrice", 1000, "price", 900, "validityDays", 0),
                Map.of("sessions", 2, "unitListPrice", 1000, "price", 900, "validityDays", -5),
                Map.of("sessions", 2, "price", 900, "validityDays", 90));
        for (Map<String, Object> b : bad) assertClientError(exchange("/v1/specialty/procedures/" + peel + "/package-template", HttpMethod.POST, authedJsonBody(c.ownerToken(), b), Map.class), b.toString());
        assertThat(exchange("/v1/specialty/procedures/" + UUID.randomUUID() + "/package-template", HttpMethod.POST, authedJsonBody(c.ownerToken(), Map.of("sessions", 2, "unitListPrice", 1, "price", 1, "validityDays", 5)), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        // price above unit list x sessions: a "package" dearer than buying singly
        ResponseEntity<Map> dear = exchange("/v1/specialty/procedures/" + peel + "/package-template", HttpMethod.POST, authedJsonBody(c.ownerToken(), Map.of("sessions", 2, "unitListPrice", 1000, "price", 99999, "validityDays", 30)), Map.class);
        assertThat(dear.getStatusCode().is5xxServerError()).isFalse();
    }
}
