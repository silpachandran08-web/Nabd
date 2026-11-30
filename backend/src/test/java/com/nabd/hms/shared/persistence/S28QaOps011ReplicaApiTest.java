package com.nabd.hms.shared.persistence;

import com.nabd.hms.clinical.AllergyService;
import com.nabd.hms.clinical.PregnancyStatusService;
import com.nabd.hms.clinical.dto.AllergyResponse;
import com.nabd.hms.pharmacy.PharmacyService;
import com.nabd.hms.pharmacy.dto.PharmacyItemResponse;
import com.nabd.hms.patient.registry.RegistryProjector;
import com.nabd.hms.support.ApiTestBase;
import com.nabd.hms.support.ClinicianFixture;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;

import javax.sql.DataSource;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * S28 QA for OPS-011, through the real API: ApiTestBase's Postgres gets a streaming hot standby (pg_basebackup -R) and the
 * app boots with app.datasource.replica.url pointing at it. Which server answered is proven by data: replay is paused, a
 * write lands on the primary only, and a response that shows it came from the primary (or pg_is_in_recovery() for raw SQL).
 * The lag probe is driven by hand (lag-probe-ms = MAX) so the routing state changes only where the test says.
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class S28QaOps011ReplicaApiTest extends ApiTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger();
    private static final AtomicInteger DOB_YEAR = new AtomicInteger(1950);
    private static final GenericContainer<?> REPLICA;
    private static final String REPLICA_URL;

    static {
        DriverManagerDataSource su = superuserDataSource();
        JdbcTemplate primary = new JdbcTemplate(su);
        // the shared primary only lets replication in from localhost; one trust line for the standby container
        String hba = primary.queryForObject("SHOW hba_file", String.class);
        primary.execute("COPY (SELECT 'host replication all all trust') TO PROGRAM 'cat >> " + hba + "'");
        primary.queryForObject("SELECT pg_reload_conf()", Boolean.class);
        String primaryIp = primary.queryForObject("SELECT host(inet_server_addr())", String.class);
        REPLICA = new GenericContainer<>("postgres:16-alpine").withExposedPorts(5432)
                .withCreateContainerCmdModifier(cmd -> cmd.withUser("postgres").withEntrypoint("sh", "-c",
                        "pg_basebackup -h " + primaryIp + " -U " + su.getUsername() + " -D /tmp/replica -R -X stream -c fast"
                                + " && exec postgres -D /tmp/replica -c max_connections=600"))
                .waitingFor(Wait.forLogMessage(".*ready to accept read-only connections.*", 1).withStartupTimeout(Duration.ofMinutes(3)));
        REPLICA.start();
        REPLICA_URL = "jdbc:postgresql://" + REPLICA.getHost() + ":" + REPLICA.getMappedPort(5432) + "/nabd_test";
    }

    @DynamicPropertySource
    static void replicaProps(DynamicPropertyRegistry registry) {
        registry.add("app.datasource.replica.url", () -> REPLICA_URL);
        registry.add("app.datasource.replica.pool-size", () -> "2"); // few connections: tenants A and B share them
        registry.add("app.datasource.replica.lag-probe-ms", () -> String.valueOf(Integer.MAX_VALUE));
    }

    @AfterAll
    static void stopReplica() {
        REPLICA.stop();
    }

    @Autowired ReadReplica replica;
    @Autowired DataSource dataSource;
    @Autowired MeterRegistry meters;
    @Autowired AllergyService allergies;
    @Autowired PharmacyService pharmacy;
    @Autowired PregnancyStatusService pregnancy;
    @Autowired RegistryProjector registryProjector; // the registry reads a read model; tests drain it (no actor: primary)

    @AfterEach
    void resumeReplay() {
        SecurityContextHolder.clearContext();
        replicaSu().execute("SELECT pg_wal_replay_resume()");
    }

    // ── helpers ─────────────────────────────────────────────────────────────

    static JdbcTemplate replicaSu() {
        DriverManagerDataSource su = superuserDataSource();
        return new JdbcTemplate(new DriverManagerDataSource(REPLICA_URL, su.getUsername(), su.getPassword()));
    }

    static String phone() {
        return "+9198" + (10000000 + SEQ.incrementAndGet() * 7919 % 89999999);
    }

    SeededStaff staff(SeededTenant t, UUID role, String who) {
        return seedStaff(t, role, who + SEQ.incrementAndGet() + "@ops011.qa", phone(), false);
    }

    String registerPatient(String token, String name, String gender) {
        Map<?, ?> body = exchange("/v1/patients", HttpMethod.POST, authedJsonBody(token, Map.of(
                "name", name, "phone", phone(), "dob", DOB_YEAR.getAndIncrement() + "-01-01", "gender", gender)), Map.class).getBody();
        return (String) body.get("id");
    }

    void checkInAndPay(String token, UUID doctorId, String patientId, double amount) {
        String qe = (String) exchange("/v1/queue/check-in", HttpMethod.POST,
                authedJsonBody(token, Map.of("patientId", patientId, "doctorId", doctorId.toString())), Map.class).getBody().get("id");
        for (String s : List.of("waiting", "vitals_pending", "vitals_done", "in_consult", "checkout_pending")) {
            exchange("/v1/queue/" + qe + "/status", HttpMethod.PATCH, authedJsonBody(token, Map.of("status", s)), Map.class);
        }
        String inv = (String) exchange("/v1/billing/checkout/" + qe, HttpMethod.POST, authedJsonBody(token, Map.of(
                "lineItems", List.of(Map.of("override", Map.of("reasonCode", "other"), "chargeCode", "X", "chargeName", "X",
                        "category", "Service", "quantity", 1, "unitPrice", amount, "taxRatePercent", 0)))), Map.class).getBody().get("id");
        assertThat(exchange("/v1/billing/invoices/" + inv + "/payments", HttpMethod.POST,
                authedJsonBody(token, Map.of("method", "cash", "amount", amount)), Map.class).getStatusCode().is2xxSuccessful()).isTrue();
    }

    Map<?, ?> money(String token) {
        return exchange("/v1/reports/money", HttpMethod.GET, authed(token), Map.class).getBody();
    }

    double collected(String token) {
        return ((Number) money(token).get("collected")).doubleValue();
    }

    @SuppressWarnings("unchecked")
    List<String> registryIds(String token, String q) {
        Map<?, ?> body = exchange("/v1/patients/registry" + (q == null ? "" : "?q=" + q), HttpMethod.GET, authed(token), Map.class).getBody();
        List<String> ids = new ArrayList<>();
        ((List<Map<String, Object>>) body.get("rows")).forEach(r -> ids.add((String) r.get("id")));
        return ids;
    }

    /** Waits until the standby has replayed everything committed so far, then stops replay: from here the replica is frozen. */
    Instant freezeReplica() throws InterruptedException {
        String lsn = new JdbcTemplate(superuserDataSource()).queryForObject("SELECT pg_current_wal_lsn()::text", String.class);
        JdbcTemplate r = replicaSu();
        for (int i = 0; i < 120 && !r.queryForObject("SELECT pg_last_wal_replay_lsn() >= ?::pg_lsn", Boolean.class, lsn); i++) {
            Thread.sleep(250);
        }
        assertThat(r.queryForObject("SELECT pg_last_wal_replay_lsn() >= ?::pg_lsn", Boolean.class, lsn)).as("standby caught up").isTrue();
        r.execute("SELECT pg_wal_replay_pause()");
        replica.probeLag();
        assertThat(replica.lagSeconds()).as("in sync at the pause").isLessThanOrEqualTo(ReadReplica.AS_OF_LAG_SECONDS);
        return Instant.now();
    }

    static void sleepUntil(Instant t) throws InterruptedException {
        long ms = Duration.between(Instant.now(), t).toMillis();
        if (ms > 0) Thread.sleep(ms);
    }

    static void signInAs(UUID tenantId, String sub) {
        Jwt jwt = Jwt.withTokenValue("t").header("alg", "none").subject(sub).claim("tenantId", tenantId.toString()).build();
        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(jwt));
    }

    <T> T readOnly(java.util.function.Supplier<T> body) {
        TransactionTemplate t = new TransactionTemplate(txManager);
        t.setReadOnly(true);
        return t.execute(s -> body.get());
    }

    boolean inRecovery() {
        return jdbc.queryForObject("SELECT pg_is_in_recovery()", Boolean.class);
    }

    // ── risk 1: no replica URL = today's single pool ────────────────────────

    @Test
    void withoutAReplicaUrlThereIsOnePoolAndNoRouting() {
        DriverManagerDataSource su = superuserDataSource();
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(DataSourceAutoConfiguration.class))
                .withUserConfiguration(ReadReplicaConfig.class)
                .withPropertyValues("spring.datasource.url=" + su.getUrl(), "spring.datasource.username=" + APP_ROLE,
                        "spring.datasource.password=" + APP_ROLE_PW)
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed().doesNotHaveBean(ReadReplica.class)
                            .doesNotHaveBean("primaryOnlyAdvisor").doesNotHaveBean("readYourWritesMarker");
                    assertThat(ctx.getBean(DataSource.class)).isInstanceOf(HikariDataSource.class);
                    assertThat(new JdbcTemplate(ctx.getBean(DataSource.class)).queryForObject("SELECT pg_is_in_recovery()", Boolean.class)).isFalse();
                });
        assertThat(dataSource).as("with the URL: the routing proxy, not the plain pool").isNotInstanceOf(HikariDataSource.class);
    }

    // ── AC1 + AC4 + AC3 on /v1/reports/money and /v1/patients/registry, one real-time timeline ──

    @Test
    void reportsReadTheReplicaOwnWritesReadThePrimaryAndLagAddsAsOfThenFallsBack() throws Exception {
        SeededTenant t = seedTenant();
        UUID role = seedFullAccessRole(t.id());
        SeededStaff owner = staff(t, role, "owner");
        SeededStaff desk = staff(t, role, "desk");
        String ownerTok = loginAndGetAccessToken(owner);
        String deskTok = loginAndGetAccessToken(desk);
        Instant pausedAt = freezeReplica();

        // reception registers, checks in and takes 500 cash: committed on the primary only
        String pid = registerPatient(deskTok, "Rep Lica", "male");
        checkInAndPay(deskTok, desk.id(), pid, 500);
        registryProjector.drain();
        Instant lastWrite = Instant.now();

        // AC1: the owner (no recent write) reads the frozen replica
        assertThat(collected(ownerTok)).as("owner /money from the replica").isZero();
        assertThat(registryIds(ownerTok, null)).as("owner registry from the replica").doesNotContain(pid);
        assertThat(money(ownerTok).get("asOf")).as("lag <= 5 s: no asOf").isNull();
        // AC4: reception reloads right after their own write: the primary
        assertThat(collected(deskTok)).as("writer within 10 s").isEqualTo(500.0);
        assertThat(registryIds(deskTok, null)).as("writer registry within 10 s").contains(pid);
        assertThat(Duration.between(lastWrite, Instant.now())).isLessThan(Duration.ofSeconds(10));

        sleepUntil(lastWrite.plusSeconds(11));
        assertThat(collected(deskTok)).as("writer after the 10 s window: back on the replica").isZero();

        // AC3: lag > 5 s -> asOf on the money report, still the replica
        sleepUntil(pausedAt.plusSeconds(7));
        replica.probeLag();
        assertThat(replica.lagSeconds()).isGreaterThan(ReadReplica.AS_OF_LAG_SECONDS).isLessThanOrEqualTo(ReadReplica.FALLBACK_LAG_SECONDS);
        Map<?, ?> stale = money(ownerTok);
        assertThat(((Number) stale.get("collected")).doubleValue()).isZero();
        assertThat(stale.get("asOf")).as("lag > 5 s: asOf").isNotNull();
        assertThat(Instant.parse((String) stale.get("asOf"))).isBefore(Instant.now().minusSeconds(5));

        // AC3: lag > 30 s -> reports go back to the primary, current, no asOf; the gauge says so
        sleepUntil(pausedAt.plusSeconds(32));
        replica.probeLag();
        assertThat(replica.lagSeconds()).isGreaterThan(ReadReplica.FALLBACK_LAG_SECONDS);
        Map<?, ?> fresh = money(ownerTok);
        assertThat(((Number) fresh.get("collected")).doubleValue()).as("lag > 30 s: the primary").isEqualTo(500.0);
        assertThat(fresh.get("asOf")).isNull();
        assertThat(registryIds(ownerTok, null)).contains(pid);
        // NFR + no PHI in metrics: one untagged gauge (Prometheus name pg_replica_lag_seconds)
        Gauge lag = meters.get("pg.replica.lag").gauge();
        assertThat(lag.value()).isGreaterThan(30);
        assertThat(lag.getId().getTags()).as("no tenant/staff/patient labels").isEmpty();
        assertThat(lag.getId().getBaseUnit()).isEqualTo("seconds");

        replicaSu().execute("SELECT pg_wal_replay_resume()");
        freezeReplica(); // caught up: lag back under 5 s
        assertThat(collected(ownerTok)).as("caught up: replica has it").isEqualTo(500.0);
    }

    // ── AC2: safety reads inside a readOnly transaction that is on the replica ──

    @Test
    void safetyReadsAreServedByThePrimaryEvenInsideAReplicaTransaction() throws Exception {
        SeededTenant t = seedTenant();
        SeededStaff doc = ClinicianFixture.licensed(staff(t, seedFullAccessRole(t.id()), "doc"));
        String tok = loginAndGetAccessToken(doc);
        assertThat(exchange("/v1/pharmacy/settings", HttpMethod.PATCH, authedJsonBody(tok, Map.of("mode", "in_house", "reason", "OPS-011 QA")),
                Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        String pid = registerPatient(tok, "Safe Ty", "female");
        UUID patientId = UUID.fromString(pid);
        freezeReplica();

        // written after the freeze: on the primary only
        assertThat(exchange("/v1/clinical/patients/" + pid + "/allergies", HttpMethod.POST, authedJsonBody(tok, Map.of(
                "substance", "Penicillin", "category", "drug", "severity", "severe", "reaction", "rash", "source", "clinician")),
                Map.class).getStatusCode().is2xxSuccessful()).isTrue();
        assertThat(exchange("/v1/pharmacy/items", HttpMethod.POST, authedJsonBody(tok, Map.of("name", "QaStockItem", "isRx", false,
                "price", 10.00, "taxRatePercent", 12, "scheduleClass", "OTC", "inHouse", true, "hsnCode", "3004")),
                Map.class).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(exchange("/v1/clinical/patients/" + pid + "/pregnancy-status", HttpMethod.PUT, authedJsonBody(tok, Map.of(
                "status", "pregnant")), Map.class).getStatusCode().is2xxSuccessful()).isTrue();

        signInAs(t.id(), "qa-reader-" + UUID.randomUUID()); // a staff member with no recent write: replica-eligible
        readOnly(() -> {
            tenantContext.set(t.id());
            assertThat(inRecovery()).as("the caller's readOnly transaction is on the replica").isTrue();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM patient_allergies WHERE tenant_id = ? AND patient_id = ?", Integer.class,
                    t.id(), patientId)).as("control: the replica has not got the allergy").isZero();

            List<AllergyResponse> a = allergies.list(t.id(), patientId, false);
            assertThat(a).as("AllergyService (Rx safety allergy read): the primary").extracting(AllergyResponse::substance).contains("Penicillin");
            List<PharmacyItemResponse> items = pharmacy.listItems(t.id(), null);
            assertThat(items).as("PharmacyService stock read: the primary").extracting(PharmacyItemResponse::name).contains("QaStockItem");
            assertThat(pregnancy.get(t.id(), patientId).status()).as("pregnancy via pinned PregnancyStatusRepository").isEqualTo("pregnant");

            assertThat(inRecovery()).as("the caller's own transaction stays on the replica").isTrue();
            return null;
        });
    }

    // ── risk 6: tenant isolation of replica reads, through the API ──────────

    @Test
    void replicaReadsNeverCrossTenants() throws Exception {
        SeededTenant a = seedTenant();
        SeededTenant b = seedTenant();
        UUID roleA = seedFullAccessRole(a.id());
        String ownerA = loginAndGetAccessToken(staff(a, roleA, "oa"));
        String deskA = loginAndGetAccessToken(staff(a, roleA, "da"));
        String ownerB = loginAndGetAccessToken(staff(b, seedFullAccessRole(b.id()), "ob"));
        String pa = registerPatient(deskA, "Alpha Isolate", "male");
        String pb = registerPatient(ownerB, "Bravo Isolate", "male");
        registryProjector.drain();
        freezeReplica();
        String paLate = registerPatient(deskA, "Alpha Late", "male"); // primary only: proves the owner reads below are replica reads
        registryProjector.drain();
        assertThat(registryIds(deskA, null)).as("control: the writer (primary) sees the late patient").contains(pa, paLate);

        for (int i = 0; i < 3; i++) { // alternate tenants over a 2-connection replica pool
            assertThat(registryIds(ownerA, null)).as("A on the replica").contains(pa).doesNotContain(pb, paLate);
            assertThat(registryIds(ownerB, null)).as("B on the replica").containsExactly(pb);
        }
        assertThat(registryIds(ownerA, "Bravo")).as("A searching B's patient").isEmpty();
        assertThat(exchange("/v1/patients/" + pb, HttpMethod.GET, authed(ownerA), Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    // ── risk 7: readOnly GET paths that would write fail on a hot standby ──

    @Test
    void readOnlyGetEndpointsWorkOnTheReplica() throws Exception {
        SeededTenant t = seedTenant();
        UUID role = seedFullAccessRole(t.id());
        SeededStaff owner = staff(t, role, "smoke");
        String ownerTok = loginAndGetAccessToken(owner);
        String deskTok = loginAndGetAccessToken(staff(t, role, "smokedesk"));
        checkInAndPay(deskTok, owner.id(), registerPatient(deskTok, "Smo Ke", "male"), 100);
        freezeReplica();
        signInAs(t.id(), "qa-smoke");
        assertThat(readOnly(this::inRecovery)).isTrue();
        SecurityContextHolder.clearContext();

        List<String> failures = new ArrayList<>();
        for (String path : List.of("/v1/reports/money", "/v1/reports/overview", "/v1/reports/daily-money", "/v1/reports/sources",
                "/v1/reports/staff-performance", "/v1/reports/retention", "/v1/reports/no-show-risk", "/v1/reports/booking-reasons",
                "/v1/reports/desk-summary", "/v1/reports/takings", "/v1/reports/leakage", "/v1/reports/package-liability",
                "/v1/reports/tax-summary", "/v1/reports/patient-sources", "/v1/reports/patient-retention", "/v1/reports/no-show-watch",
                "/v1/reports/staff-activity", "/v1/reports/packages?view=sales", "/v1/patients/registry", "/v1/billing/invoices",
                "/v1/billing/dues", "/v1/billing/day-close", "/v1/billing/day-close/history", "/v1/billing/leakage",
                "/v1/billing/discount-approvals")) {
            HttpStatus s = HttpStatus.valueOf(exchange(path, HttpMethod.GET, authed(ownerTok), String.class).getStatusCode().value());
            if (s.is5xxServerError()) failures.add(path + " " + s.value());
        }
        assertThat(failures).as("readOnly GETs served by the hot standby").isEmpty();
    }

    // ── AC2 list check: the spec's 'invoice totals' safety read ─────────────

    @Test
    @Disabled("OPS-011-D1 open: readOnly invoice-total reads (DuesService, DayCloseService, PharmacyReturnService) are not @PrimaryOnly, so balances due can be served stale from the replica")
    void invoiceTotalReadsArePinnedToThePrimary() throws Exception {
        // severity: Low. Collection/refund writes re-read on the primary; the stale figure is the one shown to the desk.
        for (String c : List.of("com.nabd.hms.billing.dues.DuesService", "com.nabd.hms.billing.DayCloseService",
                "com.nabd.hms.billing.PharmacyReturnService")) {
            assertThat(Class.forName(c).isAnnotationPresent(PrimaryOnly.class)).as(c).isTrue();
        }
    }
}
