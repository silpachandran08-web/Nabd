package com.nabd.hms.common;

import com.nabd.hms.auth.AuthPurgeJob;
import com.nabd.hms.messaging.WhatsAppMessagePurgeJob;
import com.nabd.hms.shared.PartitionMaintenance;
import com.nabd.hms.support.ApiTestBase;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.scheduling.annotation.Scheduled;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * OPS-069: outbox_events (weekly), sessions, login_attempts and whatsapp_messages (monthly) as partitions (V5450). A scratch
 * database is migrated to the version below V5450, filled with rows of every table, then migrated to the latest version: that proves the rows
 * survive the conversion. The same database then proves tenant isolation on the partitions, the claim semantics, and that
 * the age-drop removes only what is eligible. Every date is relative to now, every drop case sits in its own period.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class) // the drop tests remove the old seeded periods, the first tests count them
class Ops069PartitionApiTest extends ApiTestBase {

    private static final String DB = "ops069_mig";
    private static final UUID A = UUID.fromString("a0000000-0000-0000-0000-00000000000a");
    private static final UUID B = UUID.fromString("b0000000-0000-0000-0000-00000000000b");
    private static final UUID C = UUID.fromString("d0000000-0000-0000-0000-00000000000d");
    private static final UUID STAFF = UUID.fromString("c0000000-0000-0000-0000-00000000000c");
    private static String url;
    private static JdbcTemplate su;
    // what the old tables held before the migration
    private static long outboxRows, sessionRows, attemptRows, messageRows, outboxMaxId, attemptMaxId;
    private static final java.util.Map<String, String> BEFORE = new java.util.HashMap<>(); // table -> row count and hash of every row, read before the migration

    @BeforeAll
    static void migrateAScratchDatabaseWithDataInIt() throws Exception {
        String base = superuserConnection().getMetaData().getURL();
        try (Connection admin = superuserConnection(); Statement st = admin.createStatement()) {
            st.execute("DROP DATABASE IF EXISTS " + DB);
            st.execute("CREATE DATABASE " + DB + " OWNER " + MIGRATOR_ROLE);
        }
        url = base.substring(0, base.lastIndexOf('/') + 1) + DB;
        DriverManagerDataSource ds = dataSourceFor(superuserDataSource().getUsername(), superuserDataSource().getPassword());
        ds.setUrl(url);
        su = new JdbcTemplate(ds);
        su.execute("ALTER SCHEMA public OWNER TO " + MIGRATOR_ROLE);
        su.execute("GRANT USAGE, CREATE ON SCHEMA public TO nabd_definer");
        Flyway.configure().dataSource(url, MIGRATOR_ROLE, MIGRATOR_ROLE_PW).locations("filesystem:../db/migrations").target(String.valueOf(lastVersionBefore(5450))).load().migrate();

        su.update("INSERT INTO tenants (id, slug, name, region_code, status, timezone, data_gate) VALUES (?, 'ops069a', 'A', 'IN', 'active', 'UTC', 'live'), (?, 'ops069b', 'B', 'IN', 'active', 'UTC', 'live')", A, B);
        UUID role = UUID.randomUUID();
        su.update("INSERT INTO roles (id, tenant_id, name) VALUES (?, ?, 'r')", role, A);
        su.update("INSERT INTO staff (id, tenant_id, role_id, email, name) VALUES (?, ?, ?, 'ops069@example.test', 'S')", STAFF, A, role);
        // 150 outbox rows over 300 days, both tenants, a pending, a processing, a dead and a done mix
        su.update("INSERT INTO outbox_events (tenant_id, event_type, payload, status, created_at, updated_at) "
                + "SELECT CASE WHEN g % 2 = 0 THEN ?::uuid ELSE ?::uuid END, 'ops069.t', jsonb_build_object('n', g), "
                + "CASE WHEN g % 10 = 0 THEN 'pending' WHEN g % 10 = 5 THEN 'processing' WHEN g % 7 = 0 THEN 'dead' ELSE 'done' END, "
                + "now() - make_interval(days => g * 2), now() - make_interval(days => g * 2) FROM generate_series(1, 150) g", A, B);
        su.update("INSERT INTO sessions (tenant_id, staff_id, family_id, token_hash, created_at, expires_at, revoked_at, revoked_reason) "
                + "SELECT ?, ?, gen_random_uuid(), md5('ops069' || g), now() - make_interval(days => g * 3), now() - make_interval(days => g * 3) + interval '30 days', "
                + "CASE WHEN g > 12 THEN now() - make_interval(days => g * 3) END, CASE WHEN g > 12 THEN 'rotated' END FROM generate_series(1, 80) g", A, STAFF);
        su.update("INSERT INTO login_attempts (tenant_id, email, ip_address, succeeded, attempted_at) "
                + "SELECT CASE WHEN g % 3 = 0 THEN NULL ELSE ?::uuid END, 'ops069@example.test', '10.0.0.1', g % 2 = 0, now() - make_interval(days => g * 2) FROM generate_series(1, 120) g", A);
        su.update("INSERT INTO whatsapp_messages (tenant_id, to_phone, template_name, language, status, wamid, created_at) "
                + "SELECT CASE WHEN g % 2 = 0 THEN ?::uuid ELSE ?::uuid END, '+910000000000', 't', 'en', 'sent', 'ops069-w' || g, now() - make_interval(days => g * 20) FROM generate_series(1, 60) g", A, B);
        outboxRows = count("outbox_events");
        sessionRows = count("sessions");
        attemptRows = count("login_attempts");
        messageRows = count("whatsapp_messages");
        outboxMaxId = su.queryForObject("SELECT max(id) FROM outbox_events", Long.class);
        attemptMaxId = su.queryForObject("SELECT max(id) FROM login_attempts", Long.class);
        assertThat(List.of(outboxRows, sessionRows, attemptRows, messageRows)).containsExactly(150L, 80L, 120L, 60L);
        for (String t : List.of("outbox_events", "sessions", "login_attempts", "whatsapp_messages")) {
            BEFORE.put(t, fingerprint(t));
        }

        Flyway.configure().dataSource(url, MIGRATOR_ROLE, MIGRATOR_ROLE_PW).locations("filesystem:../db/migrations").load().migrate();
    }

    /** Flyway's target must name a migration that exists: the highest one below V5450 (other stories add their own numbers). */
    private static int lastVersionBefore(int version) throws Exception {
        try (var files = java.nio.file.Files.list(java.nio.file.Path.of("../db/migrations"))) {
            return files.map(f -> f.getFileName().toString()).filter(n -> n.matches("V\\d+__.*\\.sql"))
                    .mapToInt(n -> Integer.parseInt(n.substring(1, n.indexOf("__")))).filter(v -> v < version).max().orElseThrow();
        }
    }

    @AfterAll
    static void dropScratchDatabase() throws Exception {
        try (Connection admin = superuserConnection(); Statement st = admin.createStatement()) {
            st.execute("DROP DATABASE IF EXISTS " + DB + " WITH (FORCE)");
        }
    }

    private static long count(String table) {
        return su.queryForObject("SELECT count(*) FROM " + table, Long.class);
    }

    private static String fingerprint(String table) {
        return su.queryForObject("SELECT count(*) || ':' || COALESCE(sum(hashtextextended(o::text, 0)::numeric), 0) FROM " + table + " o", String.class);
    }

    private static boolean exists(String table) {
        return su.queryForObject("SELECT to_regclass(?) IS NOT NULL", Boolean.class, "public." + table);
    }

    /** The API role in the scratch database, with the tenant set the way the app does it (transaction-local). */
    private static Connection app(UUID tenant) throws SQLException {
        Connection c = DriverManager.getConnection(url, APP_ROLE, APP_ROLE_PW);
        c.setAutoCommit(false);
        if (tenant != null) {
            try (Statement st = c.createStatement()) {
                st.execute("SELECT set_config('app.tenant_id', '" + tenant + "', true)");
            }
        }
        return c;
    }

    private static long appCount(UUID tenant, String sql) throws SQLException {
        try (Connection c = app(tenant); Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    // ---- AC: the conversion keeps the data ----

    @Test
    @Order(1)
    void conversionKeepsEveryRowAndTheOldTableIsKeptClosed() {
        for (String t : List.of("outbox_events", "sessions", "login_attempts", "whatsapp_messages")) {
            assertThat(su.queryForObject("SELECT relkind::text FROM pg_class WHERE oid = ?::regclass", String.class, t)).as(t).isEqualTo("p");
            assertThat(su.queryForObject("SELECT pg_get_userbyid(relowner) FROM pg_class WHERE oid = ?::regclass", String.class, t)).as(t + " owner").isEqualTo("nabd_definer");
            assertThat(count(t + "_default")).as(t + " default partition is empty").isZero();
            // the old table is gone (it held PHI-bearing columns outside erasure and retention) and its names are free
            assertThat(exists(t + "_unpartitioned")).as(t + " old copy dropped").isFalse();
        }
        assertThat(su.queryForObject("SELECT pg_get_partkeydef('outbox_events'::regclass)", String.class)).isEqualTo("RANGE (created_at)");
        assertThat(su.queryForObject("SELECT pg_get_partkeydef('login_attempts'::regclass)", String.class)).isEqualTo("RANGE (attempted_at)");
        // rows, ids and timestamps are the old table's: nothing re-stamped, nothing lost, nothing duplicated
        assertThat(count("outbox_events")).isEqualTo(outboxRows);
        assertThat(count("sessions")).isEqualTo(sessionRows);
        assertThat(count("login_attempts")).isEqualTo(attemptRows);
        assertThat(count("whatsapp_messages")).isEqualTo(messageRows);
        for (String t : List.of("outbox_events", "sessions", "login_attempts", "whatsapp_messages")) {
            assertThat(fingerprint(t)).as(t + ": every row, byte for byte, as before the migration").isEqualTo(BEFORE.get(t));
        }
        // keys carry the partition key; the old identity sequences moved on, the new one continues after the highest id
        assertThat(su.queryForObject("SELECT pg_get_constraintdef(oid) FROM pg_constraint WHERE conrelid = 'outbox_events'::regclass AND contype = 'p'", String.class)).isEqualTo("PRIMARY KEY (id, created_at)");
        assertThat(su.queryForObject("SELECT pg_get_constraintdef(oid) FROM pg_constraint WHERE conrelid = 'sessions'::regclass AND contype = 'u'", String.class)).isEqualTo("UNIQUE (token_hash, created_at)");
        long next = su.queryForObject("INSERT INTO outbox_events (tenant_id, event_type, payload, status) VALUES (?, 'ops069.after', '{}', 'done') RETURNING id", Long.class, A);
        assertThat(next).isGreaterThan(outboxMaxId);
        long nextAttempt = su.queryForObject("INSERT INTO login_attempts (tenant_id, email, ip_address, succeeded) VALUES (?, 'x@example.test', '10.0.0.2', false) RETURNING id", Long.class, A);
        assertThat(nextAttempt).isGreaterThan(attemptMaxId);
        su.update("DELETE FROM outbox_events WHERE id = ?", next);
        su.update("DELETE FROM login_attempts WHERE id = ?", nextAttempt);
        // months and weeks ahead exist, indexes carry the parent's name, the dependent objects were rebuilt on the new tables
        assertThat(su.queryForObject("SELECT count(*) FROM pg_inherits WHERE inhparent = 'outbox_events'::regclass AND inhrelid::regclass::text ~ '^outbox_events_y[0-9]{4}w[0-9]{2}$'", Integer.class))
                .isGreaterThanOrEqualTo(25); // 300 days of history + the weeks ahead
        assertThat(su.queryForList("SELECT indexname FROM pg_indexes WHERE tablename ~ '^sessions_y[0-9]{4}m[0-9]{2}$' AND indexname LIKE 'idx_sessions_expires_at_y%'", String.class)).isNotEmpty();
        assertThat(su.queryForObject("SELECT pg_get_function_result('claim_outbox_events(int,int,boolean)'::regprocedure)", String.class)).isEqualTo("SETOF outbox_events");
        assertThat(su.queryForObject("SELECT count(*) FROM pg_depend d JOIN pg_rewrite r ON r.oid = d.objid WHERE r.ev_class = 'outbox_cloudevents'::regclass AND d.refobjid = 'outbox_events'::regclass", Integer.class))
                .as("the CloudEvents view reads the new table").isPositive();
        assertThat(su.queryForObject("SELECT count(*) FROM find_session_by_token_hash(md5('ops069' || 1))", Integer.class)).isEqualTo(1);
    }

    // ---- AC: RLS holds across partitions ----

    @Test
    @Order(2)
    void tenantIsolationHoldsAcrossEveryPartition() throws Exception {
        long outboxA = su.queryForObject("SELECT count(*) FROM outbox_events WHERE tenant_id = ?", Long.class, A);
        long outboxB = su.queryForObject("SELECT count(*) FROM outbox_events WHERE tenant_id = ?", Long.class, B);
        assertThat(outboxA).isPositive();
        assertThat(outboxB).isPositive();
        assertThat(su.queryForObject("SELECT count(DISTINCT tableoid) FROM outbox_events", Integer.class)).as("rows span many weekly partitions").isGreaterThan(10);
        assertThat(appCount(A, "SELECT count(*) FROM outbox_events")).isEqualTo(outboxA);
        assertThat(appCount(B, "SELECT count(*) FROM outbox_events")).isEqualTo(outboxB);
        assertThat(appCount(null, "SELECT count(*) FROM outbox_events")).as("no tenant set: nothing").isZero();
        assertThat(appCount(B, "SELECT count(*) FROM sessions")).as("tenant B owns no session").isZero();
        assertThat(appCount(A, "SELECT count(*) FROM sessions")).isEqualTo(sessionRows);
        assertThat(appCount(B, "SELECT count(*) FROM whatsapp_messages")).isEqualTo(su.queryForObject("SELECT count(*) FROM whatsapp_messages WHERE tenant_id = ?", Long.class, B));
        // login_attempts keeps its null arm: telemetry written before the tenant was known is readable, and only that
        long nullRows = su.queryForObject("SELECT count(*) FROM login_attempts WHERE tenant_id IS NULL", Long.class);
        assertThat(nullRows).isPositive();
        assertThat(appCount(B, "SELECT count(*) FROM login_attempts")).isEqualTo(nullRows);

        // a write for another tenant is refused, an update or delete of another tenant's row touches nothing
        try (Connection c = app(A); Statement st = c.createStatement()) {
            assertThatThrownBy(() -> st.execute("INSERT INTO outbox_events (tenant_id, event_type, payload) VALUES ('" + B + "', 'ops069.x', '{}')"))
                    .isInstanceOf(SQLException.class).hasMessageContaining("row-level security");
        }
        try (Connection c = app(A); Statement st = c.createStatement()) {
            assertThat(st.executeUpdate("UPDATE outbox_events SET last_error = 'x' WHERE tenant_id = '" + B + "'")).isZero();
            assertThat(st.executeUpdate("DELETE FROM whatsapp_messages WHERE tenant_id = '" + B + "'")).isZero();
            assertThat(st.executeUpdate("UPDATE outbox_events SET last_error = 'x' WHERE tenant_id = '" + A + "'")).isEqualTo((int) outboxA);
            c.rollback();
        }
        // partitions are reachable only through the parent, and each has its own forced policies as well
        String part = su.queryForObject("SELECT inhrelid::regclass::text FROM pg_inherits WHERE inhparent = 'outbox_events'::regclass ORDER BY 1 LIMIT 1", String.class);
        try (Connection c = app(A); Statement st = c.createStatement()) {
            assertThatThrownBy(() -> st.executeQuery("SELECT count(*) FROM " + part)).isInstanceOf(SQLException.class).hasMessageContaining("permission denied");
        }
        for (String t : List.of("outbox_events", "sessions", "login_attempts", "whatsapp_messages")) {
            List<String> parts = su.queryForList("SELECT c.relname FROM pg_inherits i JOIN pg_class c ON c.oid = i.inhrelid WHERE i.inhparent = ?::regclass", String.class, t);
            assertThat(parts).isNotEmpty();
            for (String p : parts) {
                assertThat(su.queryForObject("SELECT relrowsecurity AND relforcerowsecurity FROM pg_class WHERE oid = ?::regclass", Boolean.class, p)).as(p + " forced RLS").isTrue();
                assertThat(su.queryForObject("SELECT count(DISTINCT polcmd) FROM pg_policy WHERE polrelid = ?::regclass AND polcmd <> '*'", Integer.class, p)).as(p + " policies").isEqualTo(4);
                assertThat(su.queryForObject("SELECT has_table_privilege('nabd_app', ?, 'SELECT,INSERT,UPDATE,DELETE')", Boolean.class, p)).as(p).isFalse();
            }
        }
    }

    // ---- AC: claim_outbox_events keeps its semantics on the partitioned table ----

    @Test
    @Order(3)
    void claimOutboxEventsKeepsItsSemanticsAndItsPlan() throws Exception {
        su.update("DELETE FROM outbox_events WHERE event_type = 'ops069.claim'");
        su.update("INSERT INTO outbox_events (tenant_id, event_type, payload, status, next_attempt_at) SELECT ?, 'ops069.claim', '{}', 'pending', now() - make_interval(secs => g) FROM generate_series(1, 6) g", A);
        su.update("UPDATE outbox_events SET status = 'done' WHERE status IN ('pending', 'processing') AND event_type <> 'ops069.claim'"); // only the six are claimable
        try (Connection c1 = app(null); Connection c2 = app(null); Statement s1 = c1.createStatement(); Statement s2 = c2.createStatement()) {
            List<Long> first = ids(s1, "SELECT id FROM claim_outbox_events(3, 60)");
            List<Long> second = ids(s2, "SELECT id FROM claim_outbox_events(3, 60)"); // c1 has not committed: SKIP LOCKED passes over its rows
            assertThat(first).hasSize(3);
            assertThat(second).hasSize(3);
            assertThat(Set.copyOf(first)).doesNotContainAnyElementsOf(second);
            c1.commit();
            c2.commit();
        }
        assertThat(su.queryForObject("SELECT count(*) FROM outbox_events WHERE event_type = 'ops069.claim' AND status = 'processing' AND attempts = 1 AND locked_until > now()", Integer.class)).isEqualTo(6);
        assertThat(su.queryForObject("SELECT count(*) FROM claim_outbox_events(10, 60)", Integer.class)).as("leases still held").isZero();
        // an expired lease is claimed again and the attempt counter moves on, as before
        su.update("UPDATE outbox_events SET locked_until = now() - interval '1 second' WHERE event_type = 'ops069.claim'");
        assertThat(su.queryForObject("SELECT count(*) FROM claim_outbox_events(10, 60, false)", Integer.class)).isEqualTo(6);
        assertThat(su.queryForObject("SELECT min(attempts) FROM outbox_events WHERE event_type = 'ops069.claim'", Integer.class)).isEqualTo(2);
        // the plan still walks the partial claimable index of each week (partition index names carry the parent's name)
        su.update("UPDATE outbox_events SET status = 'pending', locked_until = NULL WHERE event_type = 'ops069.claim'");
        String plan;
        try (Connection c = DriverManager.getConnection(url, superuserDataSource().getUsername(), superuserDataSource().getPassword()); Statement st = c.createStatement()) {
            st.execute("SET enable_seqscan = off");
            StringBuilder sb = new StringBuilder();
            try (ResultSet rs = st.executeQuery("EXPLAIN SELECT id FROM outbox_events WHERE (status = 'pending' AND next_attempt_at <= now()) ORDER BY next_attempt_at LIMIT 5 FOR UPDATE SKIP LOCKED")) {
                while (rs.next()) sb.append(rs.getString(1)).append('\n');
            }
            plan = sb.toString();
        }
        assertThat(plan).contains("idx_outbox_events_claimable_y").contains("LockRows");
        su.update("DELETE FROM outbox_events WHERE event_type = 'ops069.claim'");
    }

    private static List<Long> ids(Statement st, String sql) throws SQLException {
        List<Long> out = new java.util.ArrayList<>();
        try (ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) out.add(rs.getLong(1));
        }
        return out;
    }

    // ---- AC: age-drop removes only eligible partitions ----

    @Test
    @Order(6)
    void outboxWeekIsDroppedOnlyWhenOldAndFreeOfUndeliveredRows() {
        su.queryForObject("SELECT partition_ensure('outbox_events', now() - interval '400 days', now())", Integer.class);
        // four weeks, all well past 90 days; each marker row sits alone in its week
        String done = week(350), pending = week(360), processing = week(370), dead = week(380), recent = week(10);
        row("outbox_events", "tenant_id, event_type, payload, status, created_at", "?, 'ops069.drop', '{}', 'done', now() - interval '350 days'", A);
        row("outbox_events", "tenant_id, event_type, payload, status, created_at", "?, 'ops069.drop', '{}', 'pending', now() - interval '360 days'", A);
        row("outbox_events", "tenant_id, event_type, payload, status, created_at", "?, 'ops069.drop', '{}', 'processing', now() - interval '370 days'", A);
        row("outbox_events", "tenant_id, event_type, payload, status, created_at", "?, 'ops069.drop', '{}', 'dead', now() - interval '380 days'", A);
        row("outbox_events", "tenant_id, event_type, payload, status, created_at", "?, 'ops069.drop', '{}', 'done', now() - interval '10 days'", A);
        assertThat(List.of(done, pending, processing, dead, recent)).allMatch(Ops069PartitionApiTest::exists);

        int dropped = PartitionMaintenance.run(su, "outbox_events", "90 days");
        assertThat(dropped).isPositive();
        assertThat(exists(done)).as("old and delivered: dropped").isFalse();
        assertThat(exists(dead)).as("old and dead: dropped (dead rows keep 90 days)").isFalse();
        assertThat(exists(pending)).as("an undelivered row keeps its week").isTrue();
        assertThat(exists(processing)).as("a claimed row keeps its week").isTrue();
        assertThat(exists(recent)).as("not yet 90 days old").isTrue();
        assertThat(su.queryForObject("SELECT count(*) FROM outbox_events WHERE event_type = 'ops069.drop' AND status IN ('pending', 'processing')", Integer.class)).as("no undelivered row was lost").isEqualTo(2);
        assertThat(count("outbox_events_default")).isZero();

        // once the rows are delivered the weeks go too; a retention under a day is refused
        su.update("UPDATE outbox_events SET status = 'done' WHERE event_type = 'ops069.drop'");
        assertThat(PartitionMaintenance.run(su, "outbox_events", "90 days")).isEqualTo(2);
        assertThat(exists(pending) || exists(processing)).isFalse();
        assertThat(exists(recent)).isTrue();
        assertThatThrownBy(() -> su.queryForObject("SELECT partition_drop_expired('outbox_events', interval '1 hour')", String.class)).hasMessageContaining("below one day");
        assertThatThrownBy(() -> su.queryForObject("SELECT partition_drop_expired('audit_log', interval '90 days')", String.class)).hasMessageContaining("not a partitioned high-churn table");
        su.update("DELETE FROM outbox_events WHERE event_type = 'ops069.drop'");
    }

    @Test
    @Order(7)
    void sessionMonthIsDroppedOnlyWhenNoSessionIsLiveOrRecentlyEnded() {
        su.queryForObject("SELECT partition_ensure('sessions', now() - interval '9 months', now())", Integer.class);
        String expired = month(7), live = month(6), endedRecently = month(5), revokedRecently = month(4), expiredToo = month(3);
        session(7, "now() - interval '200 days'", null);                       // expired long ago, rotated long ago
        session(6, "now() + interval '10 days'", null);                        // still valid: a live session in an old month
        session(5, "now() - interval '20 days'", null);                        // expired 20 days ago: inside the 30 days
        session(4, "now() - interval '200 days'", "now() - interval '5 days'"); // revoked 5 days ago
        session(3, "now() - interval '150 days'", "now() - interval '149 days'");
        assertThat(List.of(expired, live, endedRecently, revokedRecently, expiredToo)).allMatch(Ops069PartitionApiTest::exists);
        long recentSeeded = su.queryForObject("SELECT count(*) FROM sessions WHERE created_at > now() - interval '30 days' AND user_agent IS NULL", Long.class);
        long liveBefore = su.queryForObject("SELECT count(*) FROM sessions WHERE expires_at > now() AND revoked_at IS NULL AND user_agent = 'ops069'", Long.class);

        PartitionMaintenance.run(su, "sessions", "30 days");
        assertThat(exists(expired)).as("expired and revoked more than 30 days ago").isFalse();
        assertThat(exists(expiredToo)).isFalse();
        assertThat(exists(live)).as("a live session is never dropped").isTrue();
        assertThat(exists(endedRecently)).isTrue();
        assertThat(exists(revokedRecently)).isTrue();
        assertThat(su.queryForObject("SELECT count(*) FROM sessions WHERE expires_at > now() AND revoked_at IS NULL AND user_agent = 'ops069'", Long.class)).isEqualTo(liveBefore).isEqualTo(1);
        // the seeded sessions of the last 30 days are all still there
        assertThat(su.queryForObject("SELECT count(*) FROM sessions WHERE created_at > now() - interval '30 days' AND user_agent IS NULL", Long.class)).isEqualTo(recentSeeded);
        su.update("DELETE FROM sessions WHERE user_agent = 'ops069'");
    }

    @Test
    @Order(8)
    void loginAttemptMonthsPastNinetyDaysAreDropped() {
        su.queryForObject("SELECT partition_ensure('login_attempts', now() - interval '8 months', now())", Integer.class);
        String old = attemptMonth(6), mid = attemptMonth(2);
        su.update("INSERT INTO login_attempts (tenant_id, email, ip_address, succeeded, attempted_at) VALUES (?, 'o@example.test', '10.0.0.3', false, date_trunc('month', now()) - interval '6 months' + interval '3 days')", A);
        su.update("INSERT INTO login_attempts (tenant_id, email, ip_address, succeeded, attempted_at) VALUES (?, 'm@example.test', '10.0.0.3', false, date_trunc('month', now()) - interval '2 months' + interval '3 days')", A);
        long recentBefore = su.queryForObject("SELECT count(*) FROM login_attempts WHERE attempted_at > now() - interval '60 days'", Long.class);
        PartitionMaintenance.run(su, "login_attempts", "90 days");
        assertThat(exists(old)).isFalse();
        assertThat(exists(mid)).as("inside 90 days").isTrue();
        assertThat(su.queryForObject("SELECT count(*) FROM login_attempts WHERE attempted_at > now() - interval '60 days'", Long.class)).isEqualTo(recentBefore);
        su.update("DELETE FROM login_attempts WHERE email IN ('o@example.test', 'm@example.test')");
    }

    @Test
    @Order(9)
    void messageMonthsPastRetentionAreDroppedUnlessALegalHoldCoversThem() {
        su.queryForObject("SELECT partition_ensure('whatsapp_messages', now() - interval '32 months', now())", Integer.class);
        String old = messageMonth(30), held = messageMonth(28), young = messageMonth(10);
        UUID hold = UUID.randomUUID();
        su.update("INSERT INTO tenants (id, slug, name, region_code, status, timezone, data_gate) VALUES (?, 'ops069c', 'C', 'IN', 'active', 'UTC', 'live')", C);
        for (int k : new int[]{30, 28, 10}) {
            su.update("INSERT INTO whatsapp_messages (tenant_id, to_phone, template_name, language, status, created_at) VALUES (?, '+910000000069', 't', 'en', 'sent', date_trunc('month', now()) - make_interval(months => ?) + interval '3 days')",
                    k == 28 ? C : A, k);
        }
        su.update("INSERT INTO legal_holds (id, tenant_id, scope, reason, placed_by) VALUES (?, ?, 'tenant', 'ops069 test hold', gen_random_uuid())", hold, C);
        PartitionMaintenance.run(su, "whatsapp_messages", "24 months");
        assertThat(exists(old)).as("past 24 months, no hold").isFalse();
        assertThat(exists(held)).as("a message under a legal hold stays").isTrue();
        assertThat(exists(young)).isTrue();
        su.update("UPDATE legal_holds SET released_at = now(), released_by = gen_random_uuid() WHERE id = ?", hold);
        PartitionMaintenance.run(su, "whatsapp_messages", "24 months");
        assertThat(exists(held)).as("released: the month goes").isFalse();
        assertThat(exists(young)).isTrue();
        su.update("DELETE FROM whatsapp_messages WHERE to_phone = '+910000000069'");
    }

    // ---- ensure, default partition, retired deletes ----

    @Test
    @Order(4)
    void ensureIsIdempotentUsesUtcBoundariesAndRowsOutsideEveryPeriodLandInTheDefault() throws Exception {
        assertThat(su.queryForObject("SELECT partition_ensure('sessions')", Integer.class)).as("the migration already made the months ahead").isZero();
        assertThat(su.queryForObject("SELECT partition_ensure('outbox_events')", Integer.class)).isZero();
        // periods are cut at midnight UTC on a Monday whatever the session zone of the caller
        try (Connection c = DriverManager.getConnection(url, superuserDataSource().getUsername(), superuserDataSource().getPassword()); Statement st = c.createStatement()) {
            st.execute("SET TimeZone = 'Asia/Kolkata'");
            st.execute("SELECT partition_ensure('outbox_events', now(), now() + interval '8 weeks')");
        }
        assertThat(su.queryForObject("SELECT count(*) FROM pg_inherits i JOIN pg_class c ON c.oid = i.inhrelid WHERE i.inhparent = 'outbox_events'::regclass AND c.relname !~ 'default' "
                + "AND (substring(pg_get_expr(c.relpartbound, c.oid) FROM 'FROM \\(''([^'']+)''')::timestamptz AT TIME ZONE 'UTC')::time <> time '00:00'", Integer.class)).as("every week starts at midnight UTC").isZero();
        assertThat(su.queryForObject("SELECT count(*) FROM pg_inherits i JOIN pg_class c ON c.oid = i.inhrelid WHERE i.inhparent = 'outbox_events'::regclass AND c.relname !~ 'default' "
                + "AND extract(isodow FROM substring(pg_get_expr(c.relpartbound, c.oid) FROM 'FROM \\(''([^'']+)''')::timestamptz AT TIME ZONE 'UTC') <> 1", Integer.class)).as("every week starts on a Monday").isZero();
        // a row far beyond the months ahead is kept (default partition) and reported; the period cannot be created over it
        su.update("INSERT INTO login_attempts (tenant_id, email, ip_address, succeeded, attempted_at) VALUES (?, 'far@example.test', '10.0.0.4', false, now() + interval '30 months')", A);
        assertThat(su.queryForObject("SELECT partition_default_rows('login_attempts')", Long.class)).isEqualTo(1L);
        assertThat(su.queryForObject("SELECT partition_ensure('login_attempts', now(), now() + interval '31 months')", Integer.class)).isPositive(); // creates the others, skips that month with a warning
        assertThat(su.queryForObject("SELECT partition_default_rows('login_attempts')", Long.class)).isEqualTo(1L);
        su.update("DELETE FROM login_attempts WHERE email = 'far@example.test'");
        assertThat(su.queryForObject("SELECT partition_default_rows('login_attempts')", Long.class)).isZero();
        assertThatThrownBy(() -> su.queryForObject("SELECT partition_ensure('patients')", Integer.class)).hasMessageContaining("not a partitioned high-churn table");
    }

    @Test
    @Order(5)
    void theDeleteJobsAreRetiredFromTheScheduleAndTheOutboxPurgeKeepsItsOwn() throws Exception {
        for (var m : new java.lang.reflect.Method[]{AuthPurgeJob.class.getDeclaredMethod("purgeSessions"), AuthPurgeJob.class.getDeclaredMethod("purgeLoginAttempts"),
                WhatsAppMessagePurgeJob.class.getDeclaredMethod("purge")}) {
            assertThat(m.getAnnotation(Scheduled.class).cron()).as(m.getName()).isEqualTo("${app.purge.delete-cron:-}"); // "-" = never scheduled
        }
        for (var m : new java.lang.reflect.Method[]{AuthPurgeJob.class.getDeclaredMethod("maintainSessionPartitions"), AuthPurgeJob.class.getDeclaredMethod("maintainLoginAttemptPartitions"),
                WhatsAppMessagePurgeJob.class.getDeclaredMethod("maintainPartitions")}) {
            assertThat(m.getAnnotation(Scheduled.class).cron()).as(m.getName()).isEqualTo("${app.purge.cron:0 15 3 * * *}");
        }
    }

    // ---- helpers: a period's name from its age, one marker row per period ----

    private static String week(int daysAgo) {
        return su.queryForObject("SELECT 'outbox_events_y' || to_char(date_trunc('week', (now() - make_interval(days => ?)) AT TIME ZONE 'UTC'), 'IYYY') || 'w' || to_char(date_trunc('week', (now() - make_interval(days => ?)) AT TIME ZONE 'UTC'), 'IW')",
                String.class, daysAgo, daysAgo);
    }

    private static String month(int monthsAgo) {
        return monthName("sessions", monthsAgo);
    }

    private static String attemptMonth(int monthsAgo) {
        return monthName("login_attempts", monthsAgo);
    }

    private static String messageMonth(int monthsAgo) {
        return monthName("whatsapp_messages", monthsAgo);
    }

    private static String monthName(String table, int monthsAgo) {
        return su.queryForObject("SELECT ? || '_y' || to_char(date_trunc('month', now() AT TIME ZONE 'UTC') - make_interval(months => ?), 'YYYY') || 'm' || to_char(date_trunc('month', now() AT TIME ZONE 'UTC') - make_interval(months => ?), 'MM')",
                String.class, table, monthsAgo, monthsAgo);
    }

    private static void row(String table, String cols, String values, Object... args) {
        su.update("INSERT INTO " + table + " (" + cols + ") VALUES (" + values + ")", args);
    }

    private static void session(int monthsAgo, String expires, String revoked) {
        su.update("INSERT INTO sessions (tenant_id, staff_id, family_id, token_hash, user_agent, created_at, expires_at, revoked_at, revoked_reason) "
                        + "VALUES (?, ?, gen_random_uuid(), md5(random()::text), 'ops069', date_trunc('month', now()) - make_interval(months => ?) + interval '3 days', " + expires + ", "
                        + (revoked == null ? "NULL, NULL" : revoked + ", 'rotated'") + ")",
                A, STAFF, monthsAgo);
    }
}
