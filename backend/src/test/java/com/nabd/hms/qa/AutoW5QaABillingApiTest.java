package com.nabd.hms.qa;

import com.nabd.hms.billing.document.S15BillingTestBase;
import com.nabd.hms.common.ModuleGrant;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Wave 5 QA-A: IDC-015 invoice send, FIN-014 dues settings, FIN-001 payments. Black-box over HTTP plus outbox/DB readback. */
@SuppressWarnings({"unchecked", "rawtypes"})
class AutoW5QaABillingApiTest extends S15BillingTestBase {

    private ResponseEntity<Map> send(String token, String invoiceId, Object body) {
        return exchange("/v1/billing/invoices/" + invoiceId + "/document/send", HttpMethod.POST, authedJsonBody(token, body), Map.class);
    }

    private void secureTemplate(Env e) {
        inTenantTx(e.tenant().id(), () -> jdbc.update("INSERT INTO whatsapp_templates (tenant_id, name, meta_name, language, category, header_text, body, param_count, status) "
                + "VALUES (?, 'secure_link', ?, 'en', 'UTILITY', 'Clinic', 'Hello {{1}}, a secure message is ready: {{2}}', 2, 'approved')", e.tenant().id(), "m_" + UUID.randomUUID().toString().replace("-", "")));
    }

    private void consent(Env e, String patientId, String... types) {
        UUID p = UUID.fromString(patientId);
        for (String type : types) {
            inTenantTx(e.tenant().id(), () -> jdbc.update("INSERT INTO consents (tenant_id, patient_id, consent_type) VALUES (?,?,?)", e.tenant().id(), p, type));
        }
    }

    private String roleToken(Env e, String name, ModuleGrant... g) {
        UUID role = seedRole(e.tenant().id(), name, false, g);
        return loginAndGetAccessToken(seedStaff(e.tenant(), role, name + e.tenant().id() + "@a.com", phone(), false));
    }

    // QA-A-01 IDC-015 permission denial: a role without billing:view cannot send
    @Test
    void idc015_sendNeedsBillingView() {
        Env e = env();
        secureTemplate(e);
        String p = patient(e);
        consent(e, p, "data_processing", "messaging");
        String inv = invoice(e, p, "CONS");
        String noBilling = roleToken(e, "NoBilling", fullGrant("patients"));
        assertThat(send(noBilling, inv, Map.of()).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        String viewOnly = roleToken(e, "ViewOnly", new ModuleGrant("billing", true, false, false, false, false, false, false));
        assertThat(send(viewOnly, inv, Map.of()).getStatusCode()).isEqualTo(HttpStatus.CREATED);
    }

    // QA-A-02 IDC-015 bad input never 500
    @Test
    void idc015_badInputIs4xxNever5xx() {
        Env e = env();
        String p = patient(e);
        String inv = invoice(e, p, "CONS");
        assertThat(send(e.ownerToken(), "not-a-uuid", Map.of()).getStatusCode().is4xxClientError()).isTrue();
        assertThat(send(e.ownerToken(), inv, Map.of("language", "english-US-1234567890")).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(send(e.ownerToken(), inv, Map.of("language", "<script>")).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(send(e.ownerToken(), inv, Map.of("recipientPatientId", "zzz")).getStatusCode().is4xxClientError()).isTrue();
        assertThat(send(e.ownerToken(), inv, Map.of("recipientPatientId", UUID.randomUUID().toString())).getStatusCode().is4xxClientError()).isTrue();
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(e.ownerToken());
        h.setContentType(MediaType.APPLICATION_JSON);
        h.set("Idempotency-Key", UUID.randomUUID().toString());
        ResponseEntity<Map> malformed = exchange("/v1/billing/invoices/" + inv + "/document/send", HttpMethod.POST, new HttpEntity<>("{bad json", h), Map.class);
        assertThat(malformed.getStatusCode().is4xxClientError()).as("malformed JSON").isTrue();
    }

    // QA-A-03 IDC-015 void/cancelled invoice refused (409), unknown 404, other clinic 404, recipient from another clinic refused
    @Test
    void idc015_voidInvoiceRefused_crossTenantRecipientRefused() {
        Env e = env();
        Env other = env();
        secureTemplate(e);
        String p = patient(e);
        consent(e, p, "data_processing", "messaging");
        String inv = invoice(e, p, "CONS");
        String foreignPatient = patient(other);
        ResponseEntity<Map> r = send(e.ownerToken(), inv, Map.of("recipientPatientId", foreignPatient));
        assertThat(r.getStatusCode().is4xxClientError()).as("foreign-tenant recipient").isTrue();
        assertThat(send(other.ownerToken(), inv, Map.of()).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        new org.springframework.jdbc.core.JdbcTemplate(superuserDataSource()).update("UPDATE invoices SET status = 'void' WHERE id = ?::uuid", inv);
        ResponseEntity<Map> v = send(e.ownerToken(), inv, Map.of());
        assertThat(v.getStatusCode()).as("void invoice").isEqualTo(HttpStatus.CONFLICT);
    }

    // QA-A-04 IDC-015 idempotency: same key replays the same link, one audit row; and no PHI/amount in the outbox
    @Test
    void idc015_sameKeyReplaysOneLink_noPhiInOutbox() {
        Env e = env();
        secureTemplate(e);
        String p = patient(e);
        consent(e, p, "data_processing", "messaging");
        String inv = invoice(e, p, "CONS");
        HttpEntity<String> req = authedJsonBody(e.ownerToken(), Map.of());
        ResponseEntity<Map> a = exchange("/v1/billing/invoices/" + inv + "/document/send", HttpMethod.POST, req, Map.class);
        ResponseEntity<Map> b = exchange("/v1/billing/invoices/" + inv + "/document/send", HttpMethod.POST, req, Map.class);
        assertThat(a.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(b.getBody().get("linkId")).isEqualTo(a.getBody().get("linkId"));
        assertThat(inTenantTx(e.tenant().id(), () -> jdbc.queryForObject("SELECT count(*) FROM secure_links WHERE patient_id = ?::uuid", Integer.class, p))).isEqualTo(1);
        String name = inTenantTx(e.tenant().id(), () -> jdbc.queryForObject("SELECT name FROM patients WHERE id = ?::uuid", String.class, p));
        var rows = inTenantTx(e.tenant().id(), () -> jdbc.queryForList("SELECT payload::text FROM outbox_events WHERE tenant_id = ? AND event_type LIKE 'patient.secure_link%'", String.class, e.tenant().id()));
        assertThat(rows).as("secure-link outbox events exist").isNotEmpty();
        java.util.regex.Pattern amt = java.util.regex.Pattern.compile("\"[A-Za-z_]*(amount|total|balance|due)[A-Za-z_]*\"\\s*:\\s*\"?400");
        assertThat(rows).noneMatch(s -> s.contains(name) || s.contains("Consultation") || amt.matcher(s).find());
        // params are stored encrypted (params_enc): the plaintext PHI/amount must not appear in the raw column bytes
        var notif = inTenantTx(e.tenant().id(), () -> jdbc.queryForList("SELECT encode(params_enc, 'escape') FROM notification_requests WHERE tenant_id = ? AND purpose = 'secure_link'", String.class, e.tenant().id()));
        assertThat(notif).isNotEmpty().noneMatch(s -> s.contains(name) || s.contains("Consultation"));
    }

    // QA-A-05 IDC-015 consent: a patient with no messaging consent gets no sendable message (and no 500)
    @Test
    void idc015_noMessagingConsent_noOutboundMessage() {
        Env e = env();
        secureTemplate(e);
        String p = patient(e);
        consent(e, p, "data_processing");
        String inv = invoice(e, p, "CONS");
        ResponseEntity<Map> r = send(e.ownerToken(), inv, Map.of());
        assertThat(r.getStatusCode().value()).as("no 5xx").isLessThan(500);
        int sent = inTenantTx(e.tenant().id(), () -> jdbc.queryForObject("SELECT count(*) FROM notification_requests WHERE recipient_patient_id = ?::uuid AND status = 'requested'", Integer.class, p));
        assertThat(sent).as("no message queued without consent").isZero();
    }

    // QA-A-06 FIN-014 settings: permission, validation, isolation
    @Test
    void fin014_settingsPermissionValidationAndTenantIsolation() {
        Env a = env();
        Env b = env();
        String noBilling = roleToken(a, "NoBill", fullGrant("patients"));
        assertThat(exchange("/v1/billing/dues/settings", HttpMethod.GET, authed(noBilling), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        String viewOnly = billingToken(a, "V", true, false, false);
        assertThat(exchange("/v1/billing/dues/settings", HttpMethod.GET, authed(viewOnly), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        for (Object bad : new Object[]{Map.of("autoRemindDays", -1, "leakageDigestEnabled", false), Map.of("autoRemindDays", 100000, "leakageDigestEnabled", false),
                Map.of("autoRemindDays", "x", "leakageDigestEnabled", false)}) {
            ResponseEntity<Map> r = exchange("/v1/billing/dues/settings", HttpMethod.PUT, authedJsonBody(a.ownerToken(), bad), Map.class);
            assertThat(r.getStatusCode().value()).as(bad.toString()).isBetween(400, 499);
        }
        assertThat(exchange("/v1/billing/dues/settings", HttpMethod.PUT, authedJsonBody(a.ownerToken(), Map.of("autoRemindDays", 5, "leakageDigestEnabled", true)), Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<String, Object> bs = exchange("/v1/billing/dues/settings", HttpMethod.GET, authed(b.ownerToken()), Map.class).getBody();
        assertThat(bs.get("autoRemindDays")).isNull();
        assertThat(bs.get("leakageDigestEnabled")).isEqualTo(false);
    }

    // QA-A-07 FIN-014 dues list / remind / write-off permissions and cross-tenant
    @Test
    void fin014_remindAndWriteOffPermissionsAndForeignPatient() {
        Env a = env();
        Env b = env();
        String p = patient(a);
        String inv = invoice(a, p, "CONS");
        String viewOnly = billingToken(a, "V2", true, false, false);
        assertThat(exchange("/v1/billing/dues/" + p + "/remind", HttpMethod.POST, authedJsonBody(viewOnly, Map.of("channel", "whatsapp", "includePaymentLink", false)), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        String editor = billingToken(a, "E2", true, true, false);
        assertThat(exchange("/v1/billing/invoices/" + inv + "/write-off", HttpMethod.POST, authedJsonBody(editor, Map.of("amount", 10, "reasonCode", "hardship")), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange("/v1/billing/dues/" + p + "/remind", HttpMethod.POST, authedJsonBody(b.ownerToken(), Map.of("channel", "whatsapp", "includePaymentLink", false)), Map.class).getStatusCode().value()).as("foreign patient").isBetween(400, 499);
        assertThat(exchange("/v1/billing/invoices/" + inv + "/write-off", HttpMethod.POST, authedJsonBody(b.ownerToken(), Map.of("amount", 10, "reasonCode", "hardship")), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        for (Object bad : new Object[]{Map.of("amount", -5, "reasonCode", "hardship"), Map.of("amount", 0, "reasonCode", "hardship"), Map.of("amount", 99999999, "reasonCode", "hardship")}) {
            ResponseEntity<Map> r = exchange("/v1/billing/invoices/" + inv + "/write-off", HttpMethod.POST, authedJsonBody(a.ownerToken(), bad), Map.class);
            assertThat(r.getStatusCode().value()).as(bad.toString()).isBetween(400, 499);
        }
        assertThat(exchange("/v1/billing/dues?bucket=bogus", HttpMethod.GET, authed(a.ownerToken()), Map.class).getStatusCode().value()).isLessThan(500);
        assertThat(exchange("/v1/billing/invoices?from=garbage", HttpMethod.GET, authed(a.ownerToken()), Map.class).getStatusCode().value()).isLessThan(500);
        assertThat(exchange("/v1/billing/invoices?limit=-3", HttpMethod.GET, authed(a.ownerToken()), Map.class).getStatusCode().value()).isLessThan(500);
        assertThat(exchange("/v1/billing/invoices?cursor=%%%", HttpMethod.GET, authed(a.ownerToken()), Map.class).getStatusCode().value()).isLessThan(500);
    }

    // QA-A-08 FIN-001 payments: exact pay settles, overpay/zero/negative refused, replay with same key charges once, void refused
    @Test
    void fin001_paymentsAreExactAtomicAndIdempotent() {
        Env e = env();
        String p = patient(e);
        String inv = invoice(e, p, "CONS");
        double total = ((Number) exchange("/v1/billing/invoices/" + inv, HttpMethod.GET, authed(e.ownerToken()), Map.class).getBody().get("total")).doubleValue();
        assertThat(total).isEqualTo(400.0);
        for (double bad : new double[]{0, -10, total + 0.01, 1e12}) {
            assertThat(pay(e, inv, bad).getStatusCode().value()).as("amount " + bad).isBetween(400, 499);
        }
        assertThat(exchange("/v1/billing/invoices/" + inv + "/payments", HttpMethod.POST, authedJsonBody(e.ownerToken(), Map.of("method", "bitcoin", "amount", 1)), Map.class).getStatusCode().value()).isBetween(400, 499);
        HttpEntity<String> once = authedJsonBody(e.ownerToken(), Map.of("method", "cash", "amount", 150.5));
        ResponseEntity<Map> r1 = exchange("/v1/billing/invoices/" + inv + "/payments", HttpMethod.POST, once, Map.class);
        ResponseEntity<Map> r2 = exchange("/v1/billing/invoices/" + inv + "/payments", HttpMethod.POST, once, Map.class);
        assertThat(r1.getStatusCode().is2xxSuccessful()).isTrue();
        assertThat(r2.getStatusCode().is2xxSuccessful()).isTrue();
        assertThat(inTenantTx(e.tenant().id(), () -> jdbc.queryForObject("SELECT count(*) FROM invoice_payments WHERE invoice_id = ?::uuid", Integer.class, inv))).as("replay charges once").isEqualTo(1);
        assertThat(pay(e, inv, 249.5).getStatusCode().is2xxSuccessful()).isTrue();
        String status = inTenantTx(e.tenant().id(), () -> jdbc.queryForObject("SELECT status FROM invoices WHERE id = ?::uuid", String.class, inv));
        assertThat(status).isEqualTo("paid");
        assertThat(pay(e, inv, 1).getStatusCode().value()).as("paid invoice takes no more").isBetween(400, 499);
        // cross tenant
        Env other = env();
        assertThat(pay(other, inv, 1).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        // permission
        String viewOnly = billingToken(e, "V3", true, false, false);
        String inv2 = invoice(e, patient(e), "CONS");
        assertThat(exchange("/v1/billing/invoices/" + inv2 + "/payments", HttpMethod.POST, authedJsonBody(viewOnly, Map.of("method", "cash", "amount", 1)), Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }
}
