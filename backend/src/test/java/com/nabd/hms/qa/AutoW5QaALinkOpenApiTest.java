package com.nabd.hms.qa;

import com.nabd.hms.billing.document.S15BillingTestBase;
import com.nabd.hms.messaging.NotificationService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Wave 5 QA-A, PLT-041 / IDC-015 public side: wrong OTPs are logged as phi_read_log rows without secrets, lockout, forged tokens answer like expired. */
@SuppressWarnings({"unchecked", "rawtypes"})
class AutoW5QaALinkOpenApiTest extends S15BillingTestBase {

    @Autowired NotificationService notifications;

    private ResponseEntity<Map> open(String token, Object body, String ua) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        if (ua != null) h.set("User-Agent", ua);
        return http.exchange(url("/v1/public/links/" + token + "/open"), HttpMethod.POST, new HttpEntity<>(body == null ? null : tools.jackson.databind.json.JsonMapper.builder().build().writeValueAsString(body), h), Map.class);
    }

    @Test
    void wrongOtpsAreLoggedWithoutSecretsThenLocked_forgedAndMalformedTokensLookExpired() {
        Env e = env();
        inTenantTx(e.tenant().id(), () -> jdbc.update("INSERT INTO whatsapp_templates (tenant_id, name, meta_name, language, category, header_text, body, param_count, status) "
                + "VALUES (?, 'secure_link', ?, 'en', 'UTILITY', 'Clinic', 'Hello {{1}}, a secure message is ready: {{2}}', 2, 'approved')", e.tenant().id(), "m_" + UUID.randomUUID().toString().replace("-", "")));
        String p = patient(e);
        UUID pid = UUID.fromString(p);
        for (String type : new String[]{"data_processing", "messaging"}) {
            inTenantTx(e.tenant().id(), () -> jdbc.update("INSERT INTO consents (tenant_id, patient_id, consent_type) VALUES (?,?,?)", e.tenant().id(), pid, type));
        }
        String inv = invoice(e, p, "CONS");
        assertThat(exchange("/v1/billing/invoices/" + inv + "/document/send", HttpMethod.POST, authedJsonBody(e.ownerToken(), Map.of()), Map.class).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        UUID req = inTenantTx(e.tenant().id(), () -> jdbc.queryForObject("SELECT id FROM notification_requests WHERE purpose = 'secure_link' AND recipient_patient_id = ?", UUID.class, pid));
        List<String> params = notifications.claim(req).params();
        String link = params.get(1);
        String token = link.substring(link.lastIndexOf("/l/") + 3);
        assertThat(params.get(0)).doesNotContain("Test"); // first name only

        // validation and forged tokens
        assertThat(open(token, Map.of("otp", "12ab"), null).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(open(token, Map.of(), null).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        for (String bad : new String[]{"not-a-token", "AAAA", "!!!!"}) { // not base64 / wrong length; '%' sequences never reach the controller (servlet firewall)
            assertThat(open(bad, Map.of("otp", "123456"), null).getStatusCode().value()).as(bad).isEqualTo(410);
        }
        byte[] raw = new byte[48];
        System.arraycopy(java.util.Base64.getUrlDecoder().decode(token), 0, raw, 0, 16); // right clinic, random rest
        String forged = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        assertThat(open(forged, Map.of("otp", "123456"), null).getStatusCode().value()).isEqualTo(410);

        // wrong codes: 401 x4 then 423; every attempt is a phi_read_log row, no OTP/UA/token in it
        String ua = "Mozilla/5.0 (Linux; Android 14; Pixel 8) SECRET-UA-TAIL";
        int[] statuses = new int[6];
        for (int i = 0; i < 6; i++) {
            statuses[i] = open(token, Map.of("otp", "000000"), ua).getStatusCode().value();
        }
        assertThat(statuses[0]).isEqualTo(401);
        assertThat(statuses[5]).as("locked after repeated failures: %s", java.util.Arrays.toString(statuses)).isEqualTo(423);
        try {
            Thread.sleep(1500);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
        JdbcTemplate su = new JdbcTemplate(superuserDataSource());
        List<Map<String, Object>> rows = su.queryForList("SELECT * FROM phi_read_log WHERE actor_type = 'patient_link' AND tenant_id = ?", e.tenant().id());
        assertThat(rows).as("one row per attempt (6)").hasSize(6);
        assertThat(rows).allSatisfy(r -> {
            assertThat(r.get("outcome")).isEqualTo("otp_failed");
            assertThat(r.toString()).doesNotContain("000000").doesNotContain("SECRET-UA-TAIL").doesNotContain(token);
        });
        // outbox events for the link carry no token / OTP
        List<String> ev = su.queryForList("SELECT payload::text FROM outbox_events WHERE tenant_id = ?", String.class, e.tenant().id());
        assertThat(ev).noneMatch(s -> s.contains(token) || s.contains("000000"));
        // another clinic cannot see the rows through the owner listing
        Env other = env();
        ResponseEntity<Map> list = exchange("/v1/phi-read/link-opens?patientId=" + p, HttpMethod.GET, authed(other.ownerToken()), Map.class);
        assertThat(list.getStatusCode().value()).isLessThan(500);
        if (list.getStatusCode().is2xxSuccessful()) {
            assertThat((List) list.getBody().get("items")).isEmpty();
        }
    }
}
