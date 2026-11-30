package com.nabd.hms.shared.persistence;

import com.nabd.hms.common.TenantContext;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.FilterType;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionExecutionListener;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.postgresql.PostgreSQLContainer;

import javax.sql.DataSource;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * OPS-011 against a real streaming replica: a Testcontainers primary and a second container of the same image built with
 * pg_basebackup -R (standby.signal + primary_conninfo), so pg_is_in_recovery() tells which server answered each read.
 */
class ReadReplicaRoutingTest {

    static final String DB = "nabd_test";
    static final Network NET = Network.newNetwork();
    static final PostgreSQLContainer PRIMARY = new PostgreSQLContainer("postgres:16-alpine").withDatabaseName(DB)
            .withNetwork(NET).withNetworkAliases("primary")
            .withCopyToContainer(Transferable.of("echo 'host replication all all trust' >> \"$PGDATA/pg_hba.conf\"\n"),
                    "/docker-entrypoint-initdb.d/00-replication.sh")
            .withCommand("postgres", "-c", "max_connections=200", "-c", "wal_level=replica", "-c", "max_wal_senders=5");
    static GenericContainer<?> replica;
    static DriverManagerDataSource primarySu;
    static DriverManagerDataSource replicaSu;
    static UUID tenantA;
    static UUID tenantB;

    final MutableClock clock = new MutableClock();

    @BeforeAll
    static void startPrimaryAndReplica() throws Exception {
        PRIMARY.start();
        primarySu = new DriverManagerDataSource(PRIMARY.getJdbcUrl(), PRIMARY.getUsername(), PRIMARY.getPassword());
        new JdbcTemplate(primarySu).execute(Files.readString(Path.of("../infra/db/bootstrap-roles.sql"))
                .replace(":'migrator_pw'", "'nabd_migrator'").replace(":'app_pw'", "'nabd_app'").replace(":'reports_pw'", "'nabd_reports'"));
        com.nabd.hms.common.MigrateMain.migrate(PRIMARY.getJdbcUrl(), "nabd_migrator", "nabd_migrator", "filesystem:../db/migrations");
        tenantA = seedTenant();
        // same image, base backup of the running primary, then a hot standby streaming from it
        replica = new GenericContainer<>("postgres:16-alpine").withNetwork(NET).withExposedPorts(5432)
                // hot standby needs max_connections / max_wal_senders at least the primary's
                .withCreateContainerCmdModifier(cmd -> cmd.withUser("postgres").withEntrypoint("sh", "-c",
                        "pg_basebackup -h primary -U " + PRIMARY.getUsername() + " -D /tmp/replica -R -X stream -c fast"
                                + " && exec postgres -D /tmp/replica -c max_connections=200 -c max_wal_senders=5"))
                .waitingFor(Wait.forLogMessage(".*ready to accept read-only connections.*", 1)
                        .withStartupTimeout(Duration.ofMinutes(2)));
        replica.start();
        replicaSu = new DriverManagerDataSource(replicaUrl(), PRIMARY.getUsername(), PRIMARY.getPassword());
        assertThat(new JdbcTemplate(replicaSu).queryForObject("SELECT pg_is_in_recovery()", Boolean.class)).isTrue();
        tenantB = seedAndWaitForReplay(); // streaming works, and pg_last_xact_replay_timestamp() is set
    }

    /** A commit on the primary, returned once the replica has replayed it. */
    static UUID seedAndWaitForReplay() throws InterruptedException {
        UUID id = seedTenant();
        JdbcTemplate onReplica = new JdbcTemplate(replicaSu);
        for (int i = 0; i < 60 && onReplica.queryForObject("SELECT count(*) FROM departments WHERE tenant_id = ?", Integer.class, id) == 0; i++) {
            Thread.sleep(250);
        }
        assertThat(onReplica.queryForObject("SELECT count(*) FROM departments WHERE tenant_id = ?", Integer.class, id)).isOne();
        return id;
    }

    @AfterAll
    static void stop() {
        if (replica != null) replica.stop();
        PRIMARY.stop();
        NET.close();
    }

    @AfterEach
    void signOut() {
        SecurityContextHolder.clearContext();
        new JdbcTemplate(replicaSu).execute("SELECT pg_wal_replay_resume()");
    }

    static String replicaUrl() {
        return "jdbc:postgresql://" + replica.getHost() + ":" + replica.getMappedPort(5432) + "/" + DB;
    }

    static UUID seedTenant() {
        UUID id = UUID.randomUUID();
        String slug = "t" + id.toString().replace("-", "").substring(0, 12);
        JdbcTemplate su = new JdbcTemplate(primarySu);
        su.update("INSERT INTO tenants (id, slug, name, region_code, status, timezone, data_gate, consent_default_deny, day_start_minute) VALUES (?,?,?,?,?,'UTC','live',false,0)",
                id, slug, "Replica " + slug, "IN", "active");
        su.update("INSERT INTO departments (tenant_id, name, is_default) VALUES (?,'General',true)", id);
        return id;
    }

    ApplicationContextRunner runner() {
        return new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(DataSourceAutoConfiguration.class))
                .withUserConfiguration(ReadReplicaConfig.class, Beans.class)
                .withBean(Clock.class, () -> clock)
                .withPropertyValues("spring.datasource.url=" + PRIMARY.getJdbcUrl(),
                        "spring.datasource.username=nabd_app", "spring.datasource.password=nabd_app",
                        "spring.datasource.hikari.maximum-pool-size=4", "spring.datasource.hikari.minimum-idle=0",
                        "app.datasource.replica.pool-size=4", "app.datasource.replica.lag-probe-ms=" + Integer.MAX_VALUE);
    }

    ApplicationContextRunner withReplica() {
        return runner().withPropertyValues("app.datasource.replica.url=" + replicaUrl());
    }

    static void signIn(UUID tenant) {
        Jwt jwt = Jwt.withTokenValue("t").header("alg", "none").subject("staff-" + tenant).claim("tenantId", tenant.toString()).build();
        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(jwt));
    }

    static <T> T inTx(PlatformTransactionManager tm, boolean readOnly, Supplier<T> body) {
        TransactionTemplate t = new TransactionTemplate(tm);
        t.setReadOnly(readOnly);
        return t.execute(s -> body.get());
    }

    static Boolean inRecovery(JdbcTemplate jdbc) {
        return jdbc.queryForObject("SELECT pg_is_in_recovery()", Boolean.class);
    }

    @Test
    void readOnlyGoesToTheReplicaEverythingElseToThePrimary() {
        withReplica().run(ctx -> {
            JdbcTemplate jdbc = ctx.getBean(JdbcTemplate.class);
            PlatformTransactionManager tm = ctx.getBean(PlatformTransactionManager.class);
            ctx.getBean(ReadReplica.class).probeLag();
            signIn(tenantA);
            assertThat(inTx(tm, true, () -> inRecovery(jdbc))).as("readOnly").isTrue();
            assertThat(inTx(tm, false, () -> inRecovery(jdbc))).as("read-write").isFalse();
            assertThat(inRecovery(jdbc)).as("no transaction").isFalse();
            SecurityContextHolder.clearContext();
            assertThat(inTx(tm, true, () -> inRecovery(jdbc))).as("no staff actor (job, webhook, outbox)").isFalse();
        });
    }

    @Test
    void replicaIsNotUsedBeforeTheFirstLagProbe() {
        withReplica().run(ctx -> {
            signIn(tenantA);
            assertThat(inTx(ctx.getBean(PlatformTransactionManager.class), true, () -> inRecovery(ctx.getBean(JdbcTemplate.class)))).isFalse();
        });
    }

    @Test
    void primaryOnlyReadsThePrimaryEvenInsideAReplicaTransaction() {
        withReplica().run(ctx -> {
            JdbcTemplate jdbc = ctx.getBean(JdbcTemplate.class);
            PlatformTransactionManager tm = ctx.getBean(PlatformTransactionManager.class);
            TenantContext tenants = ctx.getBean(TenantContext.class);
            SafetyRead safety = ctx.getBean(SafetyRead.class);
            ctx.getBean(ReadReplica.class).probeLag();
            signIn(tenantA);
            assertThat(safety.readOnlyTx()).as("@PrimaryOnly @Transactional(readOnly)").containsExactly(false, tenantA.toString());
            List<Object> nested = inTx(tm, true, () -> {
                tenants.set(tenantA);
                assertThat(inRecovery(jdbc)).isTrue();
                List<Object> inside = safety.read();
                assertThat(inRecovery(jdbc)).as("the caller's transaction stays on the replica").isTrue();
                return inside;
            });
            assertThat(nested).as("nested pinned read: primary, same tenant").containsExactly(false, tenantA.toString());
            // a readOnly transaction that writes fails on the primary today (BEGIN READ ONLY); pinned, it still fails the same way
            assertThatThrownBy(safety::writeInReadOnly).isInstanceOf(DataAccessException.class).hasMessageContaining("read-only");
            assertThatThrownBy(() -> inTx(tm, true, () -> jdbc.update("INSERT INTO tenants (id, slug, name, region_code, status) VALUES (gen_random_uuid(),'x','x','IN','active')")))
                    .isInstanceOf(DataAccessException.class).hasMessageContaining("read-only");
        });
    }

    @Test
    void ownWriteKeepsTheActorOnThePrimaryForTheWindow() {
        withReplica().run(ctx -> {
            JdbcTemplate jdbc = ctx.getBean(JdbcTemplate.class);
            PlatformTransactionManager tm = ctx.getBean(PlatformTransactionManager.class);
            ReadReplica rr = ctx.getBean(ReadReplica.class);
            rr.probeLag();
            signIn(tenantA);
            rr.markWrite();
            assertThat(inTx(tm, true, () -> inRecovery(jdbc))).as("save then reload at +0 s").isFalse();
            clock.advance(Duration.ofSeconds(9));
            assertThat(inTx(tm, true, () -> inRecovery(jdbc))).as("+9 s").isFalse();
            signIn(tenantB);
            assertThat(inTx(tm, true, () -> inRecovery(jdbc))).as("another staff member").isTrue();
            signIn(tenantA);
            clock.advance(Duration.ofSeconds(2));
            assertThat(inTx(tm, true, () -> inRecovery(jdbc))).as("+11 s").isTrue();
        });
    }

    @Test
    void replicaReadsAreTenantIsolated() {
        withReplica().run(ctx -> {
            JdbcTemplate jdbc = ctx.getBean(JdbcTemplate.class);
            PlatformTransactionManager tm = ctx.getBean(PlatformTransactionManager.class);
            TenantContext tenants = ctx.getBean(TenantContext.class);
            ctx.getBean(ReadReplica.class).probeLag();
            signIn(tenantA);
            String sql = "SELECT tenant_id::text FROM departments WHERE tenant_id IN ('" + tenantA + "','" + tenantB + "')";
            List<String> seen = inTx(tm, true, () -> {
                tenants.set(tenantA);
                assertThat(inRecovery(jdbc)).isTrue();
                return jdbc.queryForList(sql, String.class);
            });
            assertThat(seen).containsExactly(tenantA.toString());
            assertThat(inTx(tm, true, () -> jdbc.queryForObject("SELECT current_setting('app.tenant_id', true)", String.class)))
                    .as("bound from the token at transaction start").isEqualTo(tenantA.toString());
            JdbcTemplate appOnReplica = new JdbcTemplate(new DriverManagerDataSource(replicaUrl(), "nabd_app", "nabd_app"));
            assertThat(inRecovery(appOnReplica)).isTrue();
            assertThat(appOnReplica.queryForList(sql, String.class)).as("nabd_app on the replica, no tenant bound").isEmpty();
            // nabd_reports, the role the reports pool will use, is RLS-bound on the replica too
            JdbcTemplate reports = new JdbcTemplate(new DriverManagerDataSource(replicaUrl(), "nabd_reports", "nabd_reports"));
            List<String> asReports = new TransactionTemplate(new DataSourceTransactionManager(reports.getDataSource())).execute(s -> {
                reports.queryForObject("SELECT set_config('app.tenant_id', ?, true) || set_config('app.visible_tenant_ids', ?, true)",
                        String.class, tenantB.toString(), tenantB.toString());
                assertThat(inRecovery(reports)).isTrue();
                return reports.queryForList(sql, String.class);
            });
            assertThat(asReports).containsExactly(tenantB.toString());
        });
    }

    @Test
    void lagOverFiveCarriesAsOfAndOverThirtyFallsBackToThePrimary() {
        withReplica().run(ctx -> {
            JdbcTemplate jdbc = ctx.getBean(JdbcTemplate.class);
            PlatformTransactionManager tm = ctx.getBean(PlatformTransactionManager.class);
            ReadReplica rr = ctx.getBean(ReadReplica.class);
            MeterRegistry meters = ctx.getBean(MeterRegistry.class);
            rr.probeLag();
            assertThat(rr.lagSeconds()).isZero();
            signIn(tenantA);
            assertThat(inTx(tm, true, () -> inRecovery(jdbc))).isTrue();
            assertThat(rr.asOf()).as("in sync: no asOf").isNull();
            // a fresh replayed commit, stop replay, then commit on the primary: the replica falls behind in real time
            seedAndWaitForReplay();
            new JdbcTemplate(replicaSu).execute("SELECT pg_wal_replay_pause()");
            seedTenant();
            waitForLag(rr, ReadReplica.AS_OF_LAG_SECONDS);
            assertThat(inTx(tm, true, () -> inRecovery(jdbc))).as("lag 5-30 s: still the replica").isTrue();
            clock.set(Instant.now());
            assertThat(rr.asOf()).as("lag > 5 s: asOf").isNotNull().isBefore(Instant.now().minusSeconds(5));
            waitForLag(rr, ReadReplica.FALLBACK_LAG_SECONDS);
            assertThat(meters.get("pg.replica.lag").gauge().value()).isGreaterThan(30);
            assertThat(inTx(tm, true, () -> inRecovery(jdbc))).as("lag > 30 s: the primary").isFalse();
            assertThat(rr.asOf()).as("served by the primary: current, no asOf").isNull();
            new JdbcTemplate(replicaSu).execute("SELECT pg_wal_replay_resume()");
            waitForLagAtMost(rr, 0);
            assertThat(inTx(tm, true, () -> inRecovery(jdbc))).as("caught up: back on the replica").isTrue();
        });
    }

    @Test
    void withoutAReplicaUrlNothingChanges() {
        runner().run(ctx -> {
            assertThat(ctx).doesNotHaveBean(ReadReplica.class);
            assertThat(ctx.getBean(DataSource.class)).isInstanceOf(HikariDataSource.class);
            signIn(tenantA);
            assertThat(inTx(ctx.getBean(PlatformTransactionManager.class), true, () -> inRecovery(ctx.getBean(JdbcTemplate.class)))).isFalse();
        });
    }

    static void waitForLag(ReadReplica rr, double over) throws InterruptedException {
        for (int i = 0; i < 90 && !(rr.lagSeconds() > over); i++) {
            Thread.sleep(1000);
            rr.probeLag();
        }
        assertThat(rr.lagSeconds()).isGreaterThan(over);
    }

    static void waitForLagAtMost(ReadReplica rr, double max) throws InterruptedException {
        for (int i = 0; i < 30 && rr.lagSeconds() > max; i++) {
            Thread.sleep(500);
            rr.probeLag();
        }
        assertThat(rr.lagSeconds()).isLessThanOrEqualTo(max);
    }

    @Configuration(proxyBeanMethods = false)
    @EnableTransactionManagement
    @ComponentScan(basePackages = "com.nabd.hms.common", useDefaultFilters = false,
            includeFilters = @ComponentScan.Filter(type = FilterType.REGEX, pattern = ".*\\.TenantTransactionBinder"))
    static class Beans {
        @Bean
        JdbcTemplate jdbcTemplate(DataSource ds) {
            return new JdbcTemplate(ds);
        }

        /** With the production TenantTransactionBinder, as Boot wires TransactionExecutionListener beans in the app. */
        @Bean
        DataSourceTransactionManager transactionManager(DataSource ds, List<TransactionExecutionListener> listeners) {
            DataSourceTransactionManager tm = new DataSourceTransactionManager(ds);
            tm.setTransactionExecutionListeners(listeners);
            return tm;
        }

        @Bean
        TenantContext tenantContext(JdbcTemplate jdbc) {
            return new TenantContext(jdbc);
        }

        @Bean
        MeterRegistry meterRegistry() {
            return new SimpleMeterRegistry();
        }

        @Bean
        SafetyRead safetyRead(JdbcTemplate jdbc) {
            return new SafetyRead(jdbc);
        }
    }

    @PrimaryOnly
    static class SafetyRead {
        final JdbcTemplate jdbc;

        SafetyRead(JdbcTemplate jdbc) {
            this.jdbc = jdbc;
        }

        public List<Object> read() {
            return jdbc.queryForObject("SELECT pg_is_in_recovery() AS r, NULLIF(current_setting('app.tenant_id', true), '') AS t",
                    (rs, n) -> java.util.Arrays.asList(rs.getBoolean("r"), rs.getString("t")));
        }

        @Transactional(readOnly = true)
        public List<Object> readOnlyTx() {
            return read();
        }

        @Transactional(readOnly = true)
        public void writeInReadOnly() {
            jdbc.update("INSERT INTO tenants (id, slug, name, region_code, status) VALUES (gen_random_uuid(),'y','y','IN','active')");
        }
    }

    static final class MutableClock extends Clock {
        final AtomicReference<Instant> now = new AtomicReference<>(Instant.now());

        void advance(Duration d) {
            now.updateAndGet(i -> i.plus(d));
        }

        void set(Instant i) {
            now.set(i);
        }

        @Override
        public Instant instant() {
            return now.get();
        }

        @Override
        public ZoneId getZone() {
            return ZoneId.of("UTC");
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }
    }
}
