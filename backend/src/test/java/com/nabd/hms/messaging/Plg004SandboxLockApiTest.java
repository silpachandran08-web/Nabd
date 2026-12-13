package com.nabd.hms.messaging;

import com.nabd.hms.common.OutboxDispatcher;
import com.nabd.hms.common.SandboxMessagingLock;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** PLG-OTP anti-spam: a trialing, unconverted clinic reaches only its owner's verified mobile; every drop is audited; a converted clinic is unaffected. */
class Plg004SandboxLockApiTest extends ApiTestBase {

    private static final String PEPPER = "plg-sandbox-pepper-" + UUID.randomUUID();
    private static final String OWNER_MOBILE = "+919800000071";
    private static final String OTHER_MOBILE = "+919800000072";

    @DynamicPropertySource
    static void pepper(DynamicPropertyRegistry r) {
        r.add("app.trial.hash-pepper", () -> PEPPER);
    }

    @Autowired private SandboxMessagingLock lock;
    @Autowired private WhatsAppMessageService service;
    @Autowired private WhatsAppTemplateService templates;
    @Autowired private OutboxDispatcher dispatcher;
    @Autowired private WhatsAppSignupService signup;

    private static String hmac(String v) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(PEPPER.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(v.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private SeededTenant sandboxTenant() {
        SeededTenant t = seedTenant();
        JdbcTemplate su = new JdbcTemplate(superuserDataSource());
        UUID signup = UUID.randomUUID();
        su.update("INSERT INTO master.trial_signups (id, mobile_hash, ip_hash, market, region, clinic_name, specialty, status) VALUES (?,?,?,?,?,?,?, 'ready')",
                signup, hmac("mobile:" + OWNER_MOBILE), "ip", "IN", "IN", "Sandbox Clinic", "dental");
        su.update("INSERT INTO master.provisioning_jobs (id, tenant_slug, tenant_name, region, owner_email, owner_name, brand_name, path, origin, plan_code, demo_specialty, trial_signup_id, created_tenant_id, status) " +
                "VALUES (?,?,?,?,?,?,?,'self_serve','self_serve','trial','dental',?,?,'done')", UUID.randomUUID(), "sbx-" + t.slug(), "Sandbox Clinic", "IN", "o-" + signup + "@trial.nabd.invalid", "Owner", "Sandbox Clinic", signup, t.id());
        su.update("UPDATE tenants SET status = 'trialing', data_gate = 'demo_only' WHERE id = ?", t.id());
        UUID plan = seedPlan("sbx-" + UUID.randomUUID().toString().substring(0, 8), 1000, "INR", 5);
        su.update("INSERT INTO master.subscriptions (tenant_id, plan_id, mrr_cents, currency, renewal_date, status, trial_ends_at) VALUES (?,?,1000,'INR',current_date + 30,'trialing', now() + interval '5 days')", t.id(), plan);
        return t;
    }

    @Test
    void onlyTheOwnersMobileIsAllowedWhileTheSandboxIsUnconverted() {
        SeededTenant t = sandboxTenant();
        assertThat(inTenantTx(t.id(), () -> lock.active(t.id()))).isTrue();
        assertThat(inTenantTx(t.id(), () -> lock.allowsRecipient(t.id(), OWNER_MOBILE))).isTrue();
        assertThat(inTenantTx(t.id(), () -> lock.allowsRecipient(t.id(), OTHER_MOBILE))).isFalse();
        assertThat(inTenantTx(t.id(), () -> lock.allowsRecipient(t.id(), null))).isFalse();

        new JdbcTemplate(superuserDataSource()).update("UPDATE tenants SET status = 'active' WHERE id = ?", t.id()); // converted
        assertThat(inTenantTx(t.id(), () -> lock.active(t.id()))).isFalse();
        assertThat(inTenantTx(t.id(), () -> lock.allowsRecipient(t.id(), OTHER_MOBILE))).isTrue();
    }

    @Test
    void m7_theLockFollowsTheUnconvertedSubscription_notTheDataGate() {
        SeededTenant t = sandboxTenant();
        JdbcTemplate su = new JdbcTemplate(superuserDataSource());
        su.update("ALTER TABLE tenants DISABLE TRIGGER USER");
        try { su.update("UPDATE tenants SET data_gate = 'live' WHERE id = ?", t.id()); } finally { su.update("ALTER TABLE tenants ENABLE TRIGGER USER"); } // the gate flips before payment (trigger bypassed): the anti-spam lock must hold
        assertThat(inTenantTx(t.id(), () -> lock.active(t.id()))).isTrue();
        assertThat(inTenantTx(t.id(), () -> lock.allowsRecipient(t.id(), OTHER_MOBILE))).isFalse();
        su.update("UPDATE master.subscriptions SET trial_ends_at = NULL WHERE tenant_id = ?", t.id()); // conversion clears it
        assertThat(inTenantTx(t.id(), () -> lock.active(t.id()))).isFalse();
    }

    @Test
    void embeddedSignupIsRefusedWhileTheSandboxIsUnconverted() {
        SeededTenant t = sandboxTenant();
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> inTenantTx(t.id(), () -> signup.requireEntitled()))
                .isInstanceOfSatisfying(com.nabd.hms.common.ApiException.class, e -> assertThat(e.status()).isEqualTo(org.springframework.http.HttpStatus.FORBIDDEN));
    }

    @Test
    void anOrdinaryClinicIsNeverLocked() {
        SeededTenant t = seedTenant();
        assertThat(inTenantTx(t.id(), () -> lock.active(t.id()))).isFalse();
        assertThat(inTenantTx(t.id(), () -> lock.allowsRecipient(t.id(), OTHER_MOBILE))).isTrue();
    }

    @Test
    void aSendToAnyoneButTheOwnerIsDroppedAndAuditedAndTheOwnerIsStillSent() {
        SeededTenant t = sandboxTenant();
        org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(
                new org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken(
                        org.springframework.security.oauth2.jwt.Jwt.withTokenValue("t").header("alg", "none")
                                .subject(UUID.randomUUID().toString()).claim("tenantId", t.id().toString()).build()));
        try {
            templates.create(new WhatsAppTemplateService.TemplateRequest("appointment_reminder", "en", "UTILITY", "Your visit with {{1}} is at {{2}} today.", List.of("Dr. A", "10:00")));
        } finally {
            org.springframework.security.core.context.SecurityContextHolder.clearContext();
        }
        UUID toOther = inTenantTx(t.id(), () -> service.queueTemplate(null, OTHER_MOBILE, "appointment_reminder", "en", List.of("Dr. A", "10:00")));
        UUID toOwner = inTenantTx(t.id(), () -> service.queueTemplate(null, OWNER_MOBILE, "appointment_reminder", "en", List.of("Dr. A", "10:00")));
        // one poll() is one batch: in a full suite other tests' due events can come first, so poll until both rows left 'queued'
        for (int i = 0; i < 20 && inTenantTx(t.id(), () -> jdbc.queryForObject(
                "SELECT count(*) FROM whatsapp_messages WHERE status = 'queued' AND id IN (?, ?)", Integer.class, toOther, toOwner)) > 0; i++) {
            dispatcher.poll();
        }

        assertThat(inTenantTx(t.id(), () -> jdbc.queryForObject("SELECT status FROM whatsapp_messages WHERE id = ?", String.class, toOther))).isEqualTo("blocked");
        assertThat(inTenantTx(t.id(), () -> jdbc.queryForObject("SELECT status FROM whatsapp_messages WHERE id = ?", String.class, toOwner))).isEqualTo("sent");
        List<String> audit = inTenantTx(t.id(), () -> jdbc.queryForList("SELECT after::text FROM audit_log WHERE tenant_id = ? AND action = 'messaging.sandbox_blocked'", String.class, t.id()));
        assertThat(audit).singleElement().satisfies(a -> assertThat(a).doesNotContain("9800000072").doesNotContain("Dr. A"));
    }
}
