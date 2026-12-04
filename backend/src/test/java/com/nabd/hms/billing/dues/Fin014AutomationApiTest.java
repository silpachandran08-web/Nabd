package com.nabd.hms.billing.dues;

import com.nabd.hms.billing.document.S15BillingTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** FIN-014: the dues settings, the automatic reminder (age, once per N days, consent) and the owner's leakage digest day-claim. */
@SuppressWarnings({"unchecked", "rawtypes"})
class Fin014AutomationApiTest extends S15BillingTestBase {

    @Autowired DuesJob job;

    private ResponseEntity<Map> put(String token, Object body) {
        return exchange("/v1/billing/dues/settings", HttpMethod.PUT, authedJsonBody(token, body), Map.class);
    }

    private int count(Env e, String sql) {
        return inTenantTx(e.tenant().id(), () -> jdbc.queryForObject(sql, Integer.class));
    }

    private void template(Env e, String name, int params) {
        inTenantTx(e.tenant().id(), () -> jdbc.update("""
                INSERT INTO whatsapp_templates (tenant_id, name, meta_name, language, category, header_text, body, param_count, status)
                VALUES (?, ?, ?, 'en', 'UTILITY', 'Clinic', ?, ?, 'approved')
                """, e.tenant().id(), name, "m_" + UUID.randomUUID().toString().replace("-", ""),
                java.util.stream.IntStream.rangeClosed(1, params).mapToObj(i -> "{{" + i + "}}").collect(java.util.stream.Collectors.joining(" ")), params));
    }

    @Test
    void settingsDefaultOffValidateAndNeedApprove() {
        Env e = env();
        ResponseEntity<Map> def = exchange("/v1/billing/dues/settings", HttpMethod.GET, authed(e.ownerToken()), Map.class);
        assertThat(def.getBody().get("autoRemindDays")).isNull();
        assertThat(def.getBody().get("leakageDigestEnabled")).isEqualTo(false);
        assertThat(put(e.ownerToken(), Map.of("autoRemindDays", 0, "leakageDigestEnabled", false)).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(put(billingToken(e, "Editor", true, true, false), Map.of("autoRemindDays", 7, "leakageDigestEnabled", false)).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        ResponseEntity<Map> ok = put(e.ownerToken(), Map.of("autoRemindDays", 7, "leakageDigestEnabled", true));
        assertThat(ok.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(ok.getBody().get("autoRemindDays")).isEqualTo(7);
        assertThat(count(e, "SELECT count(*) FROM audit_log WHERE action = 'billing.dues_settings_changed'")).isEqualTo(1);
    }

    @Test
    void autoReminderSendsOnlyForOldEnoughDuesOnceAndSkipsAnUnconsentedPatient() {
        Env e = env();
        template(e, "dues_reminder", 1);
        String old = patient(e), fresh = patient(e), noConsent = patient(e);
        String oldInv = invoice(e, old, "CONS"), freshInv = invoice(e, fresh, "CONS"), ncInv = invoice(e, noConsent, "CONS");
        for (String p : new String[]{old, fresh}) {
            inTenantTx(e.tenant().id(), () -> jdbc.update("INSERT INTO consents (tenant_id, patient_id, consent_type) VALUES (?, ?::uuid, 'messaging')", e.tenant().id(), p));
        }
        inTenantTx(e.tenant().id(), () -> {
            for (String inv : new String[]{oldInv, ncInv}) {
                jdbc.update("UPDATE invoices SET created_at = ? WHERE id = ?::uuid", Timestamp.from(Instant.now().minus(10, ChronoUnit.DAYS)), inv);
            }
            return null;
        });
        int others = job.run(); // clinics of earlier tests share the database; this clinic is switched off, so it adds nothing
        assertThat(count(e, "SELECT count(*) FROM dues_reminders")).isZero();
        put(e.ownerToken(), Map.of("autoRemindDays", 7, "leakageDigestEnabled", false));

        assertThat(job.run()).isEqualTo(others + 1);
        assertThat(count(e, "SELECT count(*) FROM dues_reminders WHERE patient_id = '" + old + "'")).isEqualTo(1);
        assertThat(count(e, "SELECT count(*) FROM dues_reminders WHERE patient_id = '" + fresh + "'")).isZero(); // under 7 days old
        assertThat(count(e, "SELECT count(*) FROM dues_reminders WHERE patient_id = '" + noConsent + "'")).isZero();
        job.run(); // a second pass the same day: at most one per 7 days
        assertThat(count(e, "SELECT count(*) FROM dues_reminders")).isEqualTo(1);
        assertThat(count(e, "SELECT count(*) FROM audit_log WHERE action = 'billing.dues_reminder_sent'")).isEqualTo(1);
    }

    @Test
    void leakageDigestIsClaimedOncePerClinicDayAndNeverBreaksTheRun() {
        Env e = env();
        template(e, "leakage_digest", 4);
        inTenantTx(e.tenant().id(), () -> jdbc.update("UPDATE staff SET mobile_phone = '+919999900001' WHERE tenant_id = ?", e.tenant().id()));
        String inv = invoice(e, patient(e), "CONS");
        put(e.ownerToken(), Map.of("leakageDigestEnabled", true));
        ResponseEntity<Map> w = exchange("/v1/billing/invoices/" + inv + "/write-off", HttpMethod.POST,
                authedJsonBody(e.ownerToken(), Map.of("amount", 50, "reasonCode", "hardship")), Map.class);
        assertThat(w.getStatusCode()).isEqualTo(HttpStatus.OK);
        inTenantTx(e.tenant().id(), () -> jdbc.update("UPDATE invoice_write_offs SET created_at = created_at - interval '1 day' WHERE tenant_id = ?", e.tenant().id()));

        int ran = job.run();
        assertThat(ran).isPositive();
        assertThat(count(e, "SELECT count(*) FROM dues_settings WHERE last_leakage_digest_day IS NOT NULL")).isEqualTo(1);
        assertThat(job.run()).isEqualTo(ran); // same day again: the claim fails, nothing more is sent, no error
    }
}
