package com.nabd.hms.support;

import tools.jackson.databind.ObjectMapper;
import com.nabd.hms.common.FieldCipher;
import com.nabd.hms.common.ModuleGrant;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.postgresql.PostgreSQLContainer;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Real HTTP calls against a real Postgres with RLS active — the app's tenant isolation, lockout
 * backoff, and session-reuse detection all live in SQL, so a mocked repository layer would verify
 * nothing about those (see AuthService.enforceAccountLockout's history for why this matters).
 * The Postgres container + migrations + nabd_app role are bootstrapped once per JVM in the static
 * block below (shared across every subclass); each test method seeds its own tenant so tests never
 * share mutable state.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureTestRestTemplate // PLT-032: Boot 4 no longer registers TestRestTemplate without it
@org.junit.jupiter.api.extension.ExtendWith(LogPhiCaptureExtension.class) // OPS-028
public abstract class ApiTestBase {

    protected static final String APP_ROLE = "nabd_app";
    protected static final String APP_ROLE_PW = "nabd_app";
    protected static final String MIGRATOR_ROLE = "nabd_migrator";
    protected static final String MIGRATOR_ROLE_PW = "nabd_migrator";
    protected static final String REPORTS_ROLE = "nabd_reports";
    protected static final String REPORTS_ROLE_PW = "nabd_reports";
    protected static final String STAFF_PIN = "1234";
    /** RFC 6238 test-vector-style fixed secret — deterministic so tests can compute the current code. */
    protected static final String INTERNAL_COMMS_TOKEN = java.util.UUID.randomUUID().toString();
    protected static final byte[] TOTP_SECRET = "12345678901234567890".getBytes(StandardCharsets.US_ASCII);
    protected static final String CRYPTO_KEY_B64 = Base64.getEncoder().encodeToString(new byte[32]);

    private static final PostgreSQLContainer POSTGRES =
            new PostgreSQLContainer("postgres:16-alpine").withDatabaseName("nabd_test")
                    // OPS-003 pools are 20 wide and Spring caches many contexts: the default 100 slots run out
                    .withCommand("postgres", "-c", "max_connections=600");

    static {
        POSTGRES.start();
        // OPS-003: same topology as production. Roles first (superuser), then Flyway as the table-owning
        // nabd_migrator, then the app connects as DML-only nabd_app (grants come from V210).
        bootstrapRoles();
        com.nabd.hms.common.MigrateMain.migrate(POSTGRES.getJdbcUrl(), MIGRATOR_ROLE, MIGRATOR_ROLE_PW, "filesystem:../db/migrations");
    }

    /** Postgres superuser connection — for the rare test that needs to bypass nabd_app's grants
     * entirely (e.g. simulating a direct-DB tamper nabd_app itself is structurally unable to do). */
    protected static Connection superuserConnection() throws SQLException {
        return DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    /** A DataSource for any role of the shared container (OPS-003 tests connect as nabd_migrator / nabd_reports / superuser). */
    protected static org.springframework.jdbc.datasource.DriverManagerDataSource dataSourceFor(String user, String password) {
        return new org.springframework.jdbc.datasource.DriverManagerDataSource(POSTGRES.getJdbcUrl(), user, password);
    }

    protected static org.springframework.jdbc.datasource.DriverManagerDataSource superuserDataSource() {
        return dataSourceFor(POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    /** nabd_app holds no TRUNCATE grant, so a TRUNCATE as nabd_app fails on the privilege check before any
     * BEFORE TRUNCATE trigger fires. Run it as superuser (always rolled back) so only the trigger can refuse it. */
    protected static void assertTruncateRefusedByTrigger(String sql, String expectedMessage) {
        try (Connection su = superuserConnection()) {
            su.setAutoCommit(false);
            try (Statement st = su.createStatement()) {
                st.execute(sql);
                throw new AssertionError(sql + " succeeded; the TRUNCATE trigger is missing");
            } catch (SQLException e) {
                org.assertj.core.api.Assertions.assertThat(e.getMessage()).as(sql).contains(expectedMessage);
            } finally {
                su.rollback();
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void bootstrapRoles() {
        try (Connection c = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             Statement st = c.createStatement()) {
            String sql = java.nio.file.Files.readString(java.nio.file.Path.of("../infra/db/bootstrap-roles.sql"))
                    .replace(":'migrator_pw'", "'" + MIGRATOR_ROLE_PW + "'")
                    .replace(":'app_pw'", "'" + APP_ROLE_PW + "'")
                    .replace(":'reports_pw'", "'" + REPORTS_ROLE_PW + "'");
            st.execute(sql);
        } catch (SQLException | java.io.IOException e) {
            throw new IllegalStateException("failed to bootstrap database roles", e);
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", () -> APP_ROLE);
        registry.add("spring.datasource.password", () -> APP_ROLE_PW);
        registry.add("spring.flyway.enabled", () -> "false"); // migrated as nabd_migrator above
        registry.add("app.crypto.key", () -> CRYPTO_KEY_B64);
        registry.add("app.identity.blind-index-key", () -> "test-blind-index-key-0123456789abcdef"); // ACC-036: the ID hash fails closed without a key
        registry.add("app.kms.provider", () -> "local"); // PLT-045: software KMS double; provisioned tenants get their own DEK
        registry.add("app.kms.local-master-key", () -> Base64.getEncoder().encodeToString(new java.security.SecureRandom().generateSeed(32)));
        registry.add("app.internal.comms-token", () -> INTERNAL_COMMS_TOKEN); // COM-004 claim-check service token
        // tests call OutboxDispatcher.poll() themselves; the background poll would race them for the same rows
        registry.add("app.outbox.poll-interval-ms", () -> String.valueOf(Integer.MAX_VALUE));
        registry.add("app.whatsapp.inbound.poll-interval-ms", () -> String.valueOf(Integer.MAX_VALUE)); // COM-001: tests call WhatsAppInboundProcessor.poll() themselves
        registry.add("app.registry.poll-interval-ms", () -> String.valueOf(Integer.MAX_VALUE)); // OPS-007: tests call drain() themselves
        registry.add("app.registry.reconcile-cron", () -> "-"); // never fires; tests call runAll()
        registry.add("app.billing.einvoice-worker-ms", () -> String.valueOf(Integer.MAX_VALUE)); // FIN-011: tests run the e-invoice worker themselves
        registry.add("app.insurance.preauth.worker-ms", () -> String.valueOf(Integer.MAX_VALUE)); // FIN-037: tests run the pre-auth worker themselves
        // default 20/min is realistic for one browser, not for a suite of HTTP calls from one loopback IP
        registry.add("app.auth.rate-limit-per-ip-per-minute", () -> "100000");
    }

    @LocalServerPort
    protected int port;

    @Autowired
    protected TestRestTemplate http;

    /**
     * The default HttpURLConnection-based request factory always streams the request body as of
     * Spring Framework 6.1 (setOutputStreaming/setBufferRequestBody became no-ops), which trips a
     * JDK bug: any POST that gets back a 401 response throws "cannot retry due to server
     * authentication, in streaming mode" (HttpURLConnection tries to replay the request for an
     * auth challenge and can't, since the body was already streamed). The JDK HttpClient-based
     * factory doesn't share this code path. Unrelated to anything under test; harmless to reset
     * on every test method.
     */
    @BeforeEach
    void useJdkHttpClientRequestFactory() {
        http.getRestTemplate().setRequestFactory(new org.springframework.http.client.JdkClientHttpRequestFactory());
        // OPS-025: the test driver is not one of the app's clients; observed, its literal paths (/v1/queue/<uuid>/status) land in
        // the shared context's /actuator/prometheus as http_client_requests uri labels.
        http.getRestTemplate().setObservationRegistry(io.micrometer.observation.ObservationRegistry.NOOP);
        http.getRestTemplate().setInterceptors(java.util.List.of(this::fillExpectedStatus));
    }

    private static final java.util.regex.Pattern QUEUE_STATUS_PATH = java.util.regex.Pattern.compile("/v1/queue/([0-9a-f-]{36})/status$");

    /** ACC-002: PATCH /queue/{id}/status requires expectedStatus. Suites that only drive a visit along its flow get the row's current
     * status filled in (what a screen that just read it would send); a request carrying X-Test-Raw is sent untouched. */
    private org.springframework.http.client.ClientHttpResponse fillExpectedStatus(org.springframework.http.HttpRequest request, byte[] body,
            org.springframework.http.client.ClientHttpRequestExecution next) throws java.io.IOException {
        var m = QUEUE_STATUS_PATH.matcher(request.getURI().getPath());
        if (request.getMethod() == HttpMethod.PATCH && m.find() && request.getHeaders().getFirst("X-Test-Raw") == null && body.length > 0) {
            var json = objectMapper.readTree(body);
            if (json.isObject() && !json.has("expectedStatus")) {
                try (Connection su = superuserConnection(); var st = su.prepareStatement("SELECT status FROM queue_entries WHERE id = ?::uuid")) {
                    st.setString(1, m.group(1));
                    try (var rs = st.executeQuery()) {
                        if (rs.next()) {
                            ((tools.jackson.databind.node.ObjectNode) json).put("expectedStatus", rs.getString(1));
                            body = objectMapper.writeValueAsBytes(json);
                        }
                    }
                } catch (SQLException e) {
                    throw new java.io.IOException(e);
                }
            }
        }
        return next.execute(request, body);
    }

    /** Tests call OutboxDispatcher.poll() (one batch, oldest first) and no background poll runs, so rows
     * left by earlier tests (any tenant, any event type) would fill the batch and starve the test's own row. */
    @BeforeEach
    void settleLeftoverOutboxRows() throws SQLException {
        try (Connection su = superuserConnection(); var st = su.createStatement()) {
            st.executeUpdate("UPDATE outbox_events SET status = 'done' WHERE status IN ('pending', 'processing')");
        }
    }

    @Autowired
    protected JdbcTemplate jdbc;

    @Autowired
    protected PasswordEncoder pinEncoder;

    @Autowired
    protected FieldCipher cipher;

    @Autowired
    protected ObjectMapper objectMapper;

    @Autowired
    protected com.nabd.hms.common.TenantContext tenantContext;

    @Autowired
    protected org.springframework.transaction.PlatformTransactionManager txManager;

    protected String url(String path) {
        return "http://localhost:" + port + path;
    }

    protected record SeededTenant(UUID id, String slug) {
    }

    protected record SeededOwner(UUID id, String email) {
    }

    protected record SeededBrand(UUID id, UUID ownerId, String name) {
    }

    protected record SeededOperator(UUID id, String email) {
    }

    protected record SeededStaff(UUID id, UUID tenantId, String slug, String email, UUID roleId) {
    }

    /**
     * RLS on every tenant-scoped table checks app.tenant_id, set via SET LOCAL (see TenantContext) —
     * that only survives for the lifetime of one transaction, and a bare JdbcTemplate.update() call
     * has no transaction of its own, so each call would silently grab a fresh, unscoped connection.
     * Mirrors exactly what every real service method does: tenantContext.set() then repo calls,
     * all inside one @Transactional boundary.
     */
    protected <T> T inTenantTx(UUID tenantId, java.util.function.Supplier<T> work) {
        org.springframework.transaction.support.TransactionTemplate tt =
                new org.springframework.transaction.support.TransactionTemplate(txManager);
        return tt.execute(status -> {
            tenantContext.set(tenantId);
            return work.get();
        });
    }

    protected void inTenantTx(UUID tenantId, Runnable work) {
        inTenantTx(tenantId, () -> {
            work.run();
            return null;
        });
    }

    /** A SeededTenant handle for a clinic the test inserted itself (e.g. another region). */
    protected SeededTenant tenantHandle(UUID id, String slug) {
        return new SeededTenant(id, slug);
    }

    protected SeededTenant seedTenant() {
        UUID id = UUID.randomUUID();
        String slug = "t" + id.toString().replace("-", "").substring(0, 12);
        // ADM-002: seeded clinics are 'live' (INSERT is not guarded) so the many tests that register patients keep working;
        // DataGateApiTest flips a tenant back to demo_only to cover the gate. IDC-006: seeded clinics stay on the legacy consent rule (patients without a consent row stay readable) so the many fixtures that register patients keep working; Idc006* tests switch consent_default_deny on. UTC as before OPS-061: the region default would move every suite's clinic day. ACC-005: day start 00:00 for the same reason (fixtures run hours from 00:00 around the clock; the 04:00 default is covered by Acc005ClinicDayApiTest).
        jdbc.update("INSERT INTO tenants (id, slug, name, region_code, status, timezone, data_gate, consent_default_deny, day_start_minute) VALUES (?,?,?,?,?,'UTC','live',false,0)",
                id, slug, "Test Clinic " + slug, "IN", "active");
        // Every tenant gets a default department the moment it exists — same backfill guarantee
        // V37's migration gives every already-provisioned tenant, and ProvisioningStepRunner gives
        // every newly-provisioned one. queue_entries.department_id is NOT NULL and check-in falls
        // back to this row for any doctor with no department assigned yet.
        inTenantTx(id, () -> jdbc.update(
                "INSERT INTO departments (tenant_id, name, is_default) VALUES (?,'General',true)", id));
        return new SeededTenant(id, slug);
    }

    // owners/brands/tenants carry no RLS (see V6 migration) — plain inserts, no inTenantTx needed.

    protected SeededOwner seedOwner(String email) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO owners (id, name, email, pin_hash, status) VALUES (?,?,?,?,'active')",
                id, "Test Owner", email, pinEncoder.encode(STAFF_PIN));
        return new SeededOwner(id, email);
    }

    protected SeededBrand seedBrand(SeededOwner owner, String name) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO brands (id, owner_id, name, status) VALUES (?,?,?,'active')", id, owner.id(), name);
        return new SeededBrand(id, owner.id(), name);
    }

    /** A fresh clinic (with a full-access built-in role, so an owner entering it gets full permissions) under this brand. */
    protected SeededTenant seedClinicInBrand(SeededBrand brand) {
        SeededTenant tenant = seedTenant();
        jdbc.update("UPDATE tenants SET brand_id = ? WHERE id = ?", brand.id(), tenant.id());
        seedFullAccessRole(tenant.id());
        return tenant;
    }

    protected String ownerLoginPendingToken(SeededOwner owner) {
        ResponseEntity<Map> resp = http.postForEntity(url("/v1/owners/auth/login"), jsonBody(Map.of(
                "email", owner.email(), "pin", STAFF_PIN)), Map.class);
        if (resp.getStatusCode() != HttpStatus.OK) {
            throw new IllegalStateException("seeded owner login failed: " + resp.getStatusCode() + " " + resp.getBody());
        }
        return (String) resp.getBody().get("pendingToken");
    }

    // master.operators/sessions/login_attempts carry no RLS either (see V7 migration) — plain inserts.

    protected SeededOperator seedOperator(String email, String role, boolean mfaEnabled) {
        UUID id = UUID.randomUUID();
        byte[] mfaSecretEnc = mfaEnabled ? cipher.encrypt(TOTP_SECRET, FieldCipher.Aad.of("platform", "master.operators", "mfa_secret", id)) : null;
        jdbc.update("INSERT INTO master.operators (id, name, email, pin_hash, role, status, mfa_enabled, mfa_secret_enc) " +
                        "VALUES (?,?,?,?,?,'active',?,?)",
                id, "Test Operator", email, pinEncoder.encode(STAFF_PIN), role, mfaEnabled, mfaSecretEnc);
        return new SeededOperator(id, email);
    }

    protected String platformLoginAndGetAccessToken(SeededOperator operator) {
        ResponseEntity<Map> resp = http.postForEntity(url("/v1/platform/auth/login"), jsonBody(Map.of(
                "email", operator.email(), "pin", STAFF_PIN)), Map.class);
        if (resp.getStatusCode() != HttpStatus.OK) {
            throw new IllegalStateException("seeded operator login failed: " + resp.getStatusCode() + " " + resp.getBody());
        }
        return (String) resp.getBody().get("accessToken");
    }

    // master.plans/subscriptions/discount_requests carry no RLS (see V18 migration) — plain inserts.

    protected UUID seedPlan(String code, int monthlyPriceCents, String currency, int seatLimit) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO master.plans (id, code, name, monthly_price_cents, currency, seat_limit, active) " +
                        "VALUES (?,?,?,?,?,?,true)",
                id, code, code, monthlyPriceCents, currency, seatLimit);
        return id;
    }

    protected static ModuleGrant fullGrant(String module) {
        return new ModuleGrant(module, true, true, true, true, true, true, true);
    }

    /** Owner-style role: full grants on staff/patients/queue/setup, matching every @PreAuthorize in the controllers. */
    protected UUID seedFullAccessRole(UUID tenantId) {
        return seedRole(tenantId, "Owner", true, fullGrant("staff"), fullGrant("patients"), fullGrant("queue"),
                fullGrant("setup"), fullGrant("clinical"), fullGrant("billing"), fullGrant("specialty_dental"),
                fullGrant("reports"), fullGrant("pharmacy"), fullGrant("packages"), fullGrant("nursing"),
                fullGrant("departments"));
    }

    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.security.oauth2.jwt.JwtEncoder bgStepUpEncoder;

    /** A doctor-like role that may use break-glass (PLT-012 gate: clinical break-glass grant, not a built-in owner). */
    protected UUID seedBreakGlassDoctorRole(UUID tenantId) {
        return seedRole(tenantId, "Doctor", false, new ModuleGrant("queue", true, true, false, false, false, false, false),
                new ModuleGrant("clinical", false, false, false, false, false, false, false, true));
    }

    /** POST /auth/break-glass/activate with a freshly minted break_glass step-up token; extra headers (e.g. X-Forwarded-For) optional. */
    @SuppressWarnings("unchecked")
    protected ResponseEntity<Map> activateBreakGlass(String accessToken, String reasonText, HttpHeaders extra) {
        return activateBreakGlass(accessToken, reasonText, extra, null);
    }

    /** IDC-030: a grant names ONE patient; a null patientId seeds a throwaway patient in the caller's clinic. */
    protected UUID seedBreakGlassPatient(String accessToken) {
        try {
            Map<String, Object> c = objectMapper.readValue(java.util.Base64.getUrlDecoder().decode(accessToken.split("\\.")[1]), Map.class);
            UUID tenant = UUID.fromString((String) c.get("tenantId"));
            UUID patient = UUID.randomUUID();
            inTenantTx(tenant, () -> jdbc.update("INSERT INTO patients (id, tenant_id, name, phone, dob, gender) VALUES (?,?,?,?,?,?)",
                    patient, tenant, "Bg Patient", "+9190" + (10000000 + (int) (Math.random() * 89999999)), java.sql.Date.valueOf("1980-01-01"), "other"));
            return patient;
        } catch (tools.jackson.core.JacksonException e) {
            throw new IllegalStateException(e);
        }
    }

    /** A freshly minted step-up token (purpose break_glass) for the caller of accessToken; also used to review a grant. */
    protected String breakGlassStepUp(String accessToken) {
        return stepUpToken(accessToken, "break_glass");
    }

    /** A step-up token (purpose "step_up") as the generic X-Step-Up-Token gate expects it. */
    protected String stepUpToken(String accessToken, String purpose) {
        try {
            Map<String, Object> c = objectMapper.readValue(java.util.Base64.getUrlDecoder().decode(accessToken.split("\\.")[1]), Map.class);
            java.time.Instant now = java.time.Instant.now();
            org.springframework.security.oauth2.jwt.JwtClaimsSet.Builder b = org.springframework.security.oauth2.jwt.JwtClaimsSet.builder()
                    .issuer("https://api.nabd.health").issuedAt(now).expiresAt(now.plusSeconds(300)).id(java.util.UUID.randomUUID().toString())
                    .subject((String) c.get("sub")).claim("purpose", purpose).claim("sid", c.get("sid"));
            com.nabd.hms.shared.security.TokenType.STEP_UP.stamp(b, com.nabd.hms.shared.security.Audience.STEP_UP);
            return bgStepUpEncoder.encode(org.springframework.security.oauth2.jwt.JwtEncoderParameters.from(b.build())).getTokenValue();
        } catch (tools.jackson.core.JacksonException e) {
            throw new IllegalStateException(e);
        }
    }

    protected ResponseEntity<Map> activateBreakGlass(String accessToken, String reasonText, HttpHeaders extra, UUID patientId) {
        UUID patient = patientId != null ? patientId : seedBreakGlassPatient(accessToken);
        try {
            String stepUp = breakGlassStepUp(accessToken);
            HttpEntity<String> req = authedJsonBodyWithHeader(accessToken, "X-Step-Up-Token", stepUp,
                    Map.of("reasonCode", "unconscious_patient", "reasonText", reasonText, "patientId", patient.toString()));
            if (extra != null) {
                HttpHeaders h = new HttpHeaders();
                h.putAll(req.getHeaders());
                h.putAll(extra);
                req = new HttpEntity<>(req.getBody(), h);
            }
            return exchange("/v1/auth/break-glass/activate", HttpMethod.POST, req, Map.class);
        } catch (tools.jackson.core.JacksonException e) {
            throw new IllegalStateException(e);
        }
    }

    protected UUID seedRole(UUID tenantId, String name, boolean builtIn, ModuleGrant... grants) {
        UUID id = UUID.randomUUID();
        String json = writeJson(List.of(grants));
        inTenantTx(tenantId, () -> jdbc.update(
                "INSERT INTO roles (id, tenant_id, name, built_in, grants) VALUES (?,?,?,?,?::jsonb)",
                id, tenantId, name, builtIn, json));
        return id;
    }

    protected SeededStaff seedStaff(SeededTenant tenant, UUID roleId, String email, String mobilePhone, boolean mfaEnabled) {
        return seedStaff(tenant, roleId, email, mobilePhone, mfaEnabled, true, true);
    }

    /** NB-041's dual-channel gate blocks all patient-data endpoints unless both flags are true — see PatientService. */
    protected SeededStaff seedStaff(SeededTenant tenant, UUID roleId, String email, String mobilePhone, boolean mfaEnabled,
                                     boolean emailVerified, boolean mobileVerified) {
        UUID id = UUID.randomUUID();
        byte[] mfaSecretEnc = mfaEnabled ? cipher.encrypt(TOTP_SECRET, FieldCipher.Aad.of(tenant.id(), "staff", "mfa_secret", id)) : null;
        inTenantTx(tenant.id(), () -> jdbc.update("""
                INSERT INTO staff (id, tenant_id, role_id, email, name, mobile_phone, pin_hash, status,
                                    email_verified, mobile_verified, mfa_enabled, mfa_secret_enc)
                VALUES (?,?,?,?,?,?,?,'active',?,?,?,?)
                """,
                id, tenant.id(), roleId, email, "Test Staff", mobilePhone, pinEncoder.encode(STAFF_PIN),
                emailVerified, mobileVerified, mfaEnabled, mfaSecretEnc));
        return new SeededStaff(id, tenant.id(), tenant.slug(), email, roleId);
    }

    /** Full login round-trip over real HTTP — exercises the same code path a real client hits. */
    protected String loginAndGetAccessToken(SeededStaff staff) {
        ResponseEntity<Map> resp = http.postForEntity(url("/v1/auth/login"), jsonBody(Map.of(
                "tenantSlug", staff.slug(), "email", staff.email(), "pin", STAFF_PIN)), Map.class);
        if (resp.getStatusCode() != HttpStatus.OK) {
            throw new IllegalStateException("seeded login failed: " + resp.getStatusCode() + " " + resp.getBody());
        }
        return (String) resp.getBody().get("accessToken");
    }

    protected HttpEntity<String> jsonBody(Object body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return new HttpEntity<>(writeJson(body), headers);
    }

    protected HttpEntity<String> authedJsonBody(String accessToken, Object body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(accessToken);
        headers.set("Idempotency-Key", UUID.randomUUID().toString()); // PLT-026: required by @Idempotent endpoints, ignored elsewhere
        return new HttpEntity<>(writeJson(body), headers);
    }

    protected HttpEntity<Void> authed(String accessToken) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(accessToken);
        headers.set("Idempotency-Key", UUID.randomUUID().toString()); // PLT-026: body-less POSTs (sign, approve, book)
        return new HttpEntity<>(headers);
    }

    protected HttpEntity<String> authedJsonBodyWithHeader(String accessToken, String headerName, String headerValue, Object body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(accessToken);
        headers.set("Idempotency-Key", UUID.randomUUID().toString());
        if (headerValue != null) {
            headers.set(headerName, headerValue);
        }
        return new HttpEntity<>(writeJson(body), headers);
    }

    protected <T> ResponseEntity<T> exchange(String path, HttpMethod method, HttpEntity<?> entity, Class<T> responseType) {
        if (method == HttpMethod.POST && "/v1/pharmacy/dispenses".equals(path) && entity.getBody() instanceof String json) {
            if (autoVerifyDispense) {
                verifyBeforeDispense(entity.getHeaders(), json);
            }
            counselBeforeDispense(entity.getHeaders(), json);
        }
        return http.exchange(url(path), method, entity, responseType);
    }

    /** PHL-017: POST /v1/pharmacy/dispenses is gated by the pharmacist's verification. Tests of other pharmacy stories do not care, so by default
     *  their dispense calls are preceded by a best-effort verification of the same lines (override with a reason where an alert needs one).
     *  The PHL-017 tests set this false and verify (or not) themselves. */
    protected boolean autoVerifyDispense = true;

    /** CLN-025: a dispense needs the claimant's counselling sign-off. Tests of other stories get it recorded before their dispense call;
     *  the CLN-025 tests set this false and sign off (or not) themselves. Best effort: a failure is the dispense call's own to report. */
    protected boolean autoCounselDispense = true;

    @SuppressWarnings({"unchecked", "rawtypes"})
    private void counselBeforeDispense(HttpHeaders sent, String json) {
        if (!autoCounselDispense) {
            return;
        }
        try {
            Object entry = objectMapper.readValue(json, Map.class).get("worklistEntryId");
            if (entry != null) {
                HttpHeaders h = new HttpHeaders();
                h.set("Authorization", sent.getFirst("Authorization"));
                http.exchange(url("/v1/pharmacy/worklist/" + entry + "/counselling"), HttpMethod.POST, new HttpEntity<>(h), Map.class);
            }
        } catch (Exception ignored) {
            // the dispense itself answers
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private void verifyBeforeDispense(HttpHeaders sent, String json) {
        try {
            Map body = objectMapper.readValue(json, Map.class);
            Object entry = body.get("worklistEntryId");
            if (entry == null || !(body.get("lines") instanceof java.util.List<?> lines)) {
                return;
            }
            java.util.List<Map<String, Object>> checked = new java.util.ArrayList<>();
            for (Object o : lines) {
                Map l = (Map) o;
                if (l.get("itemId") != null && l.get("notDispensedReason") == null) {
                    checked.add(Map.of("lineRef", l.get("prescriptionItemId"), "itemId", l.get("itemId")));
                }
            }
            HttpHeaders h = new HttpHeaders();
            h.setContentType(MediaType.APPLICATION_JSON);
            h.set("Authorization", sent.getFirst("Authorization"));
            Map alerts = http.exchange(url("/v1/pharmacy/worklist/" + entry + "/verification/check"), HttpMethod.POST,
                    new HttpEntity<>(writeJson(Map.of("lines", checked)), h), Map.class).getBody();
            java.util.Set<Object> needing = new java.util.HashSet<>();
            if (alerts != null) {
                for (Object a : (java.util.List) alerts.get("alerts")) {
                    if (Boolean.TRUE.equals(((Map) a).get("requiresDecision"))) needing.add(((Map) a).get("lineRef"));
                }
            }
            java.util.List<Map<String, Object>> decisions = new java.util.ArrayList<>();
            for (Map<String, Object> c : checked) {
                decisions.add(needing.contains(c.get("lineRef")) ? Map.of("lineRef", c.get("lineRef"), "itemId", c.get("itemId"), "decision", "override", "reason", "test override")
                        : Map.of("lineRef", c.get("lineRef"), "itemId", c.get("itemId"), "decision", "ok"));
            }
            h.set("Idempotency-Key", UUID.randomUUID().toString());
            http.exchange(url("/v1/pharmacy/worklist/" + entry + "/verification"), HttpMethod.POST,
                    new HttpEntity<>(writeJson(Map.of("lineDecisions", decisions)), h), Map.class);
        } catch (RuntimeException e) {
            // best effort: the dispense that follows shows the real error
        }
    }

    /** Same RFC 6238 algorithm as TotpService.generate() — kept independent rather than reaching into a package-private method. */
    protected String currentTotpCode() {
        // PLT-003 replay guard: one account may not reuse a time-step, so successive codes within a test
        // walk the accepted drift window (-1, 0, +1); a test needing the same code twice uses totpCodeAtOffset.
        return totpCodeAtOffset(Math.min(totpCursor++, 2) - 1);
    }

    private int totpCursor;

    @BeforeEach
    void resetTotpCursor() {
        totpCursor = 0;
    }

    protected String totpCodeAtOffset(int stepOffset) {
        long counter = Instant.now().getEpochSecond() / 30 + stepOffset;
        try {
            byte[] data = ByteBuffer.allocate(8).putLong(counter).array();
            Mac mac = Mac.getInstance("HmacSHA1");
            mac.init(new SecretKeySpec(TOTP_SECRET, "HmacSHA1"));
            byte[] hash = mac.doFinal(data);
            int offset = hash[hash.length - 1] & 0xF;
            int binary = ((hash[offset] & 0x7f) << 24)
                    | ((hash[offset + 1] & 0xff) << 16)
                    | ((hash[offset + 2] & 0xff) << 8)
                    | (hash[offset + 3] & 0xff);
            int otp = binary % 1_000_000;
            return String.format("%06d", otp);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private String writeJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
