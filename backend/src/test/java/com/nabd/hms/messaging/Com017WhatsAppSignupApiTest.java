package com.nabd.hms.messaging;

import com.nabd.hms.common.ModuleGrant;
import com.nabd.hms.shared.security.Audience;
import com.nabd.hms.shared.security.TokenType;
import com.nabd.hms.support.S16E16FakeServicesBase;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * COM-017 (Core side): the owner connects the clinic's own WhatsApp number. Meta and the Comms Gateway are the fake gateway of
 * {@link S16E16FakeServicesBase}; the gateway's own behaviour (Graph steps, token vault, routing) is proved in services/comms-gateway.
 * Covers AC1 (202 + 'verifying'), AC2 (code and token never in the response, the audit row or the logs), AC5 (not entitled: 403 and the upgrade path).
 */
@ExtendWith(OutputCaptureExtension.class)
@SuppressWarnings({"unchecked", "rawtypes"})
class Com017WhatsAppSignupApiTest extends S16E16FakeServicesBase {

    private static final AtomicInteger SEQ = new AtomicInteger(17000);
    private static final String META_CODE = "AQD-meta-code-" + UUID.randomUUID();

    @Autowired JwtEncoder encoder;
    @Autowired com.nabd.hms.common.OutboxDispatcher dispatcher;

    private record Clinic(SeededTenant t, SeededStaff owner, String token) {
    }

    private JdbcTemplate su() {
        return new JdbcTemplate(superuserDataSource());
    }

    private static String phone() {
        return "+9198" + (40000000 + SEQ.incrementAndGet() * 7);
    }

    @BeforeEach
    @AfterEach
    void resetFake() {
        onboardingStatus = 202;
        onboardingReply = "{\"senderAccountId\":\"" + UUID.randomUUID() + "\",\"status\":\"verifying\"}";
        ONBOARDING_BODIES.clear();
    }

    private Clinic clinic() {
        SeededTenant t = seedTenant();
        SeededStaff owner = seedStaff(t, seedFullAccessRole(t.id()), "com017-" + SEQ.incrementAndGet() + "@a.com", phone(), false);
        return new Clinic(t, owner, loginAndGetAccessToken(owner));
    }

    private String stepUp(String access, String target) throws Exception {
        Map<String, Object> c = objectMapper.readValue(Base64.getUrlDecoder().decode(access.split("\\.")[1]), Map.class);
        Instant now = Instant.now();
        JwtClaimsSet.Builder b = JwtClaimsSet.builder().issuer("https://api.nabd.health").issuedAt(now).expiresAt(now.plusSeconds(300)).id(UUID.randomUUID().toString())
                .subject((String) c.get("sub")).claim("purpose", "step_up").claim("sid", c.get("sid")).claim("tenantId", c.get("tenantId")).claim("target", target);
        TokenType.STEP_UP.stamp(b, Audience.STEP_UP);
        return encoder.encode(JwtEncoderParameters.from(b.build())).getTokenValue();
    }

    private static Map<String, Object> body() {
        return Map.of("code", META_CODE, "phoneNumberId", "109876543210", "wabaId", "209876543210");
    }

    private ResponseEntity<Map> signup(String token, String stepUp, String idempotencyKey) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.setBearerAuth(token);
        h.set("Idempotency-Key", idempotencyKey);
        if (stepUp != null) h.set("X-Step-Up-Token", stepUp);
        return exchange("/v1/integrations/whatsapp/embedded-signup", HttpMethod.POST, new HttpEntity<>(objectMapper.writeValueAsString(body()), h), Map.class);
    }

    private ResponseEntity<Map> signup(Clinic c) throws Exception {
        return signup(c.token(), stepUp(c.token(), "whatsapp-signup"), UUID.randomUUID().toString());
    }

    private ResponseEntity<Map> overview(String token) {
        return exchange("/v1/integrations/whatsapp", HttpMethod.GET, authed(token), Map.class);
    }

    private UUID plan(String op, String name, List<String> modules) {
        ResponseEntity<Map> r = exchange("/v1/platform/plans", HttpMethod.POST, authedJsonBody(op, Map.of(
                "code", "p-" + UUID.randomUUID(), "name", name, "monthlyPriceCents", 1, "currency", "INR",
                "active", true, "modules", modules, "limits", Map.of("seats", 5, "branches", 2))), Map.class);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return UUID.fromString((String) r.getBody().get("id"));
    }

    private void subscribe(String op, UUID tenant, UUID plan) {
        ResponseEntity<Map> r = exchange("/v1/platform/billing/subscriptions/" + tenant, HttpMethod.POST, authedJsonBody(op,
                Map.of("planId", plan.toString(), "mrrCents", 100000, "renewalDate", LocalDate.now().plusDays(30).toString())), Map.class);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    /** A clinic whose plan does not include own_whatsapp_number; returns the clinic and the name of a plan that does. */
    private Clinic notEntitledClinic(String[] upgradePlanName) {
        String op = platformLoginAndGetAccessToken(seedOperator("sa-" + UUID.randomUUID() + "@nabd.internal", "super_admin", false));
        UUID without = plan(op, "NoWa-" + UUID.randomUUID(), List.of("billing"));
        upgradePlanName[0] = "AaWa-" + UUID.randomUUID();
        plan(op, upgradePlanName[0], List.of("billing", "own_whatsapp_number"));
        Clinic c = clinic();
        subscribe(op, c.t().id(), without);
        return c;
    }

    @Test
    void anEntitledOwnerWithStepUpGets202AndTheGatewayReceivesTheCodeTheIdsAndTheCatalogue(CapturedOutput out) throws Exception {
        Clinic c = clinic();
        ResponseEntity<Map> r = signup(c);

        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(r.getBody()).containsOnlyKeys("senderAccountId", "status");
        assertThat(r.getBody().get("status")).isEqualTo("verifying");
        assertThat(UUID.fromString((String) r.getBody().get("senderAccountId"))).isNotNull();

        assertThat(ONBOARDING_BODIES).hasSize(1);
        String sent = ONBOARDING_BODIES.get(0);
        assertThat(sent).contains(META_CODE).contains("109876543210").contains("209876543210").contains("templates");

        // AC2: the code is in no response body, no audit row and no log line
        assertThat(r.getBody().toString()).doesNotContain(META_CODE);
        List<String> audit = su().queryForList("SELECT after::text FROM audit_log WHERE tenant_id = ? AND action = 'whatsapp.signup_started'", String.class, c.t().id());
        assertThat(audit).hasSize(1);
        assertThat(audit.get(0)).contains("109876543210").contains((String) r.getBody().get("senderAccountId")).doesNotContain(META_CODE);
        assertThat(out.getAll()).doesNotContain(META_CODE);
    }

    @Test
    void theSameIdempotencyKeyReplaysTheFirstAnswerAndCallsTheGatewayOnce() throws Exception {
        Clinic c = clinic();
        String key = UUID.randomUUID().toString();
        ResponseEntity<Map> first = signup(c.token(), stepUp(c.token(), "whatsapp-signup"), key);
        ResponseEntity<Map> second = signup(c.token(), stepUp(c.token(), "whatsapp-signup"), key);
        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(second.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(second.getBody().get("senderAccountId")).isEqualTo(first.getBody().get("senderAccountId"));
        assertThat(ONBOARDING_BODIES).hasSize(1);
    }

    @Test
    void withoutAStepUpOrWithAnotherTargetNothingReachesTheGateway() throws Exception {
        Clinic c = clinic();
        ResponseEntity<Map> none = signup(c.token(), null, UUID.randomUUID().toString());
        assertThat(none.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(none.getBody().get("type")).asString().contains("step-up-required");
        ResponseEntity<Map> wrong = signup(c.token(), stepUp(c.token(), "offboarding"), UUID.randomUUID().toString());
        assertThat(wrong.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(ONBOARDING_BODIES).isEmpty();
    }

    @Test
    void aStaffMemberWhoIsNotTheOwnerIsRefusedEvenWithSetupEdit() throws Exception {
        Clinic c = clinic();
        UUID role = seedRole(c.t().id(), "Manager", false, new ModuleGrant("setup", true, true, true, true, true, true, true));
        SeededStaff manager = seedStaff(c.t(), role, "com017-mgr-" + SEQ.incrementAndGet() + "@a.com", phone(), false);
        String token = loginAndGetAccessToken(manager);
        ResponseEntity<Map> r = signup(token, stepUp(token, "whatsapp-signup"), UUID.randomUUID().toString());
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(ONBOARDING_BODIES).isEmpty();
    }

    @Test
    void aStaffMemberWithoutSetupEditIsRefused() throws Exception {
        Clinic c = clinic();
        UUID role = seedRole(c.t().id(), "Desk", false, new ModuleGrant("queue", true, true, true, true, true, true, true));
        SeededStaff desk = seedStaff(c.t(), role, "com017-desk-" + SEQ.incrementAndGet() + "@a.com", phone(), false);
        String token = loginAndGetAccessToken(desk);
        assertThat(signup(token, stepUp(token, "whatsapp-signup"), UUID.randomUUID().toString()).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(overview(token).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    void aPlanWithoutTheEntitlementIsRefusedWithNotEntitledBeforeTheStepUpIsSpent() throws Exception {
        String[] upgrade = new String[1];
        Clinic c = notEntitledClinic(upgrade);
        String stepUp = stepUp(c.token(), "whatsapp-signup");
        ResponseEntity<Map> r = signup(c.token(), stepUp, UUID.randomUUID().toString());
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(r.getBody().get("type")).asString().contains("not-entitled");
        assertThat(r.getBody().get("title")).isEqualTo("NOT_ENTITLED");
        assertThat(ONBOARDING_BODIES).isEmpty();
    }

    @Test
    void theOverviewOfANotEntitledOwnerNamesTheUpgradePlanAndHasNoSenders() throws Exception {
        String[] upgrade = new String[1];
        Clinic c = notEntitledClinic(upgrade);
        Map<String, Object> o = overview(c.token()).getBody();
        assertThat(o.get("entitled")).isEqualTo(false);
        assertThat(o.get("signupAvailable")).isEqualTo(false);
        assertThat(o.get("senders")).isEqualTo(List.of());
        assertThat(o.get("upgradePlan")).asString().isNotBlank();
        assertThat(su().queryForList("SELECT p.name FROM master.plans p JOIN master.plan_entitlements e ON e.plan_id = p.id AND e.plan_version = p.version "
                + "WHERE p.active AND e.module_code = 'own_whatsapp_number'", String.class)).contains((String) o.get("upgradePlan"));
        assertThat(o.get("metaAppId")).isNull();
    }

    @Test
    void theOverviewOfAnEntitledClinicListsItsSendersAndTheSharedFallbackWhileNoneIsActive() {
        Clinic c = clinic();
        Map<String, Object> o = overview(c.token()).getBody();
        assertThat(o.get("entitled")).isEqualTo(true);
        assertThat(o.get("sharedFallback")).isEqualTo(true);
        List<Map<String, Object>> senders = (List<Map<String, Object>>) o.get("senders");
        assertThat(senders).hasSize(1);
        assertThat(senders.get(0)).containsEntry("status", "verifying").containsEntry("kind", "TENANT").containsEntry("templatesTotal", 3);
        // the gateway's unknown field is dropped, and a token field could not leak through this record
        assertThat(senders.get(0)).doesNotContainKeys("extra", "token", "accessToken");
    }

    @Test
    void theGatewaysRefusalsReachTheOwnerAsTheirOwnCodes() throws Exception {
        Clinic c = clinic();
        onboardingStatus = 409;
        onboardingReply = "{\"error\":\"SENDER_EXISTS\"}";
        ResponseEntity<Map> exists = signup(c);
        assertThat(exists.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(exists.getBody().get("type")).asString().contains("sender-exists");

        onboardingStatus = 422;
        onboardingReply = "{\"error\":\"META_CODE_INVALID\"}";
        ResponseEntity<Map> bad = signup(c);
        assertThat(bad.getStatusCode().value()).isEqualTo(422); // enum constant renamed UNPROCESSABLE_CONTENT in newer Spring
        assertThat(bad.getBody().get("type")).asString().contains("meta-code-invalid");

        onboardingStatus = 502;
        onboardingReply = "{\"error\":\"META_UNAVAILABLE\"}";
        assertThat(signup(c).getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        // no audit row for a signup that never started
        assertThat(su().queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'whatsapp.signup_started'", Integer.class, c.t().id())).isZero();
    }

    @Test
    void anotherClinicDoesNotSeeTheFirstClinicsAuditRowAndTheTenantHeaderIsTheCallers() throws Exception {
        Clinic a = clinic();
        Clinic b = clinic();
        signup(a);
        assertThat(su().queryForObject("SELECT count(*) FROM audit_log WHERE tenant_id = ? AND action = 'whatsapp.signup_started'", Integer.class, b.t().id())).isZero();
        assertThat(COMMS_SEEN).anyMatch(s -> s.contains("POST /internal/v1/senders/onboarding") && s.endsWith("tenant=" + a.t().id()));
    }

    @Test
    void adm005_aFailedVerificationIsRecordedWithItsCode_andTheSecondOpensOneOperatorTicketWithoutPatientData() throws Exception {
        Clinic c = clinic();
        UUID t = c.t().id();
        // RC8 m4: the owner's own bad input (4xx) does not count as a failed step or open a ticket
        onboardingStatus = 422;
        onboardingReply = "{\"error\":\"META_CODE_INVALID\"}";
        assertThat(signup(c).getStatusCode().value()).isEqualTo(422);
        for (int i = 0; i < 5; i++) dispatcher.poll();
        assertThat(su().queryForObject("SELECT count(*) FROM master.activation_steps WHERE tenant_id = ? AND step = 'whatsapp'", Integer.class, t)).isZero();

        // Gateway/5xx failures count toward the activation funnel; the second opens one operator ticket without patient data or Meta code
        onboardingStatus = 502;
        onboardingReply = "{\"error\":\"META_UNAVAILABLE\"}";
        assertThat(signup(c).getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        for (int i = 0; i < 5; i++) dispatcher.poll();
        assertThat(su().queryForMap("SELECT status, attempts, last_error_code, ticket_id FROM master.activation_steps WHERE tenant_id = ? AND step = 'whatsapp'", t))
                .containsEntry("status", "failed").containsEntry("attempts", 1).containsEntry("last_error_code", "MESSAGING_UNAVAILABLE").containsEntry("ticket_id", null);
        assertThat(signup(c).getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        for (int i = 0; i < 5; i++) dispatcher.poll();
        Map<String, Object> ticket = su().queryForMap("SELECT id, description FROM master.support_tickets WHERE tenant_id = ?", t);
        assertThat((String) ticket.get("description")).contains(t.toString(), "step whatsapp", "MESSAGING_UNAVAILABLE").doesNotContain(META_CODE);
        assertThat(su().queryForObject("SELECT ticket_id FROM master.activation_steps WHERE tenant_id = ? AND step = 'whatsapp'", UUID.class, t)).isEqualTo(ticket.get("id"));
    }
}
