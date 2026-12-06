package com.nabd.hms.identity.internal;

import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** IDC-032: the identity plane's roles, bootstrap and Flyway against a real Postgres, and the boot self-check that guards them. Passwords are throwaway test values. */
class Idc032IdentityRolesTest extends ApiTestBase {

    private static final String OWNER_PW = "t_" + UUID.randomUUID();
    private static final String RUNTIME_PW = "t_" + UUID.randomUUID();
    private static JdbcTemplate su;
    private static JdbcTemplate owner;
    private static JdbcTemplate runtime;
    private static DriverManagerDataSource suDs;

    @BeforeAll
    static void bootstrap() throws Exception {
        suDs = superuserDataSource();
        su = new JdbcTemplate(suDs);
        String sql = Files.readString(Path.of("../infra/db/bootstrap-identity-roles.sql"))
                .replace(":'identity_owner_pw'", "'" + OWNER_PW + "'").replace(":'identity_pw'", "'" + RUNTIME_PW + "'");
        su.execute(sql);
        int n = IdentityMigrateMain.migrate(suDs.getUrl(), "nabd_identity_owner", OWNER_PW, "filesystem:../db/identity/migrations");
        assertThat(n).isEqualTo(5); // V1 schema and roles, V2 persons (IDC-033), V3 chain_directory, V4 practitioners, V5 practitioners RLS
        owner = new JdbcTemplate(dataSourceFor("nabd_identity_owner", OWNER_PW));
        runtime = new JdbcTemplate(dataSourceFor("nabd_identity", RUNTIME_PW));
    }

    @AfterAll
    static void cleanUp() {
        // leave the shared container as other suites expect it: no identity schema (their schema scans would see it) and no identity roles
        su.execute("DROP OWNED BY nabd_identity CASCADE"); // two statements: one statement over both roles hits "could not find tuple for default ACL"
        su.execute("DROP OWNED BY nabd_identity_owner CASCADE");
        su.execute("DROP ROLE nabd_identity_owner");
        su.execute("DROP ROLE nabd_identity");
    }

    @Test
    void identityFlywayRunsAsTheOwnerAndTheRuntimeRoleOwnsNothing() {
        assertThat(su.queryForObject("SELECT nspowner::regrole::text FROM pg_namespace WHERE nspname = 'identity'", String.class)).isEqualTo("nabd_identity_owner");
        assertThat(su.queryForObject("SELECT tableowner FROM pg_tables WHERE schemaname = 'identity' AND tablename = 'flyway_schema_history'", String.class))
                .isEqualTo("nabd_identity_owner");
        owner.execute("CREATE TABLE identity.idc032_t (id uuid PRIMARY KEY, region text NOT NULL)");
        try {
            assertThat(su.queryForList("SELECT tableowner FROM pg_tables WHERE schemaname = 'identity' AND tableowner <> 'nabd_identity_owner'", String.class)).isEmpty();
            // the runtime role got DML through default privileges, but not DDL
            owner.execute("ALTER TABLE identity.idc032_t ENABLE ROW LEVEL SECURITY");
            owner.execute("ALTER TABLE identity.idc032_t FORCE ROW LEVEL SECURITY");
            owner.execute("CREATE POLICY p ON identity.idc032_t USING (true) WITH CHECK (true)");
            runtime.update("INSERT INTO identity.idc032_t VALUES (gen_random_uuid(), 'IN')");
            assertThat(runtime.queryForObject("SELECT count(*) FROM identity.idc032_t", Integer.class)).isEqualTo(1);
            assertThatThrownBy(() -> runtime.execute("DROP TABLE identity.idc032_t")).rootCause().hasMessageContaining("must be owner");
            assertThatThrownBy(() -> runtime.execute("CREATE TABLE identity.idc032_x (id int)")).rootCause().hasMessageContaining("permission denied");
            assertThatThrownBy(() -> runtime.queryForList("SELECT * FROM identity.flyway_schema_history")).rootCause().hasMessageContaining("permission denied");
        } finally {
            owner.execute("DROP TABLE identity.idc032_t");
        }
    }

    /** The privilege scan: the tenant role has nothing on identity.*, the identity role nothing on the tenant plane. */
    @Test
    void privilegeScanBothDirections() {
        owner.execute("CREATE TABLE identity.idc032_scan (id uuid PRIMARY KEY)");
        owner.execute("ALTER TABLE identity.idc032_scan ENABLE ROW LEVEL SECURITY");
        owner.execute("ALTER TABLE identity.idc032_scan FORCE ROW LEVEL SECURITY");
        owner.execute("CREATE FUNCTION identity.idc032_fn() RETURNS int LANGUAGE sql AS 'SELECT 1'");
        try {
            assertThat(IdentityRoleSelfCheck.tenantSideViolations(jdbc)).as("nabd_app").isEmpty();
            assertThat(IdentityRoleSelfCheck.tenantSideViolations(new JdbcTemplate(dataSourceFor(REPORTS_ROLE, REPORTS_ROLE_PW)))).as("nabd_reports").isEmpty();
            assertThat(IdentityRoleSelfCheck.identitySideViolations(runtime)).isEmpty();
            assertThat(su.queryForObject("SELECT has_schema_privilege('nabd_app', 'identity', 'USAGE') OR has_schema_privilege('nabd_app', 'identity', 'CREATE')", Boolean.class)).isFalse();
            assertThat(su.queryForObject("SELECT has_function_privilege('nabd_app', 'identity.idc032_fn()', 'EXECUTE')", Boolean.class)).isFalse();
            assertThatThrownBy(() -> jdbc.queryForList("SELECT * FROM identity.idc032_scan")).rootCause().hasMessageContaining("permission denied");
            assertThatThrownBy(() -> jdbc.queryForObject("SELECT identity.idc032_fn()", Integer.class)).rootCause().hasMessageContaining("permission denied");
            // the other direction: the identity role cannot read a tenant table or become a tenant role
            assertThatThrownBy(() -> runtime.queryForList("SELECT * FROM public.tenants")).rootCause().hasMessageContaining("permission denied");
            assertThatThrownBy(() -> runtime.queryForList("SELECT * FROM public.patients")).rootCause().hasMessageContaining("permission denied");
            assertThatThrownBy(() -> runtime.execute("SET ROLE nabd_app")).rootCause().hasMessageContaining("permission denied");
        } finally {
            owner.execute("DROP FUNCTION identity.idc032_fn()");
            owner.execute("DROP TABLE identity.idc032_scan");
        }
    }

    /** S1: a SECURITY DEFINER function outside identity that PUBLIC may execute is a tenant-plane entry point for the identity role. */
    @Test
    void theIdentityScanReportsTenantPlaneDefinerFunctionsItCanExecute() {
        su.execute("CREATE FUNCTION public.idc032_definer() RETURNS int LANGUAGE sql SECURITY DEFINER AS 'SELECT 1'");
        try {
            assertThat(IdentityRoleSelfCheck.identitySideViolations(runtime)).anyMatch(v -> v.contains("definer functions") && v.contains("idc032_definer"));
            su.execute("REVOKE EXECUTE ON FUNCTION public.idc032_definer() FROM PUBLIC");
            assertThat(IdentityRoleSelfCheck.identitySideViolations(runtime)).isEmpty();
        } finally {
            su.execute("DROP FUNCTION public.idc032_definer()");
        }
    }

    /** S2: an unqualified name must never resolve into public for the runtime or owner role. */
    @Test
    void theIdentityRolesPinTheirSearchPath() {
        assertThat(su.queryForObject("SELECT string_agg(rolname, ',' ORDER BY rolname) FROM pg_roles r JOIN pg_db_role_setting s ON s.setrole = r.oid "
                + "WHERE rolname IN ('nabd_identity','nabd_identity_owner') AND s.setconfig @> ARRAY['search_path=identity, pg_catalog']", String.class))
                .isEqualTo("nabd_identity,nabd_identity_owner");
    }

    @Test
    void theSelfCheckCatchesAGrantToTheTenantRoleAndATableWithoutForcedRls() {
        owner.execute("CREATE TABLE identity.idc032_bad (id uuid PRIMARY KEY)");
        try {
            assertThat(IdentityRoleSelfCheck.tenantSideViolations(jdbc)).anyMatch(v -> v.contains("identity tables without enabled+forced RLS") && v.contains("idc032_bad"));
            owner.execute("ALTER TABLE identity.idc032_bad ENABLE ROW LEVEL SECURITY"); // enabled but not forced is still a violation
            assertThat(IdentityRoleSelfCheck.tenantSideViolations(jdbc)).anyMatch(v -> v.contains("without enabled+forced RLS"));
            owner.execute("ALTER TABLE identity.idc032_bad FORCE ROW LEVEL SECURITY");
            assertThat(IdentityRoleSelfCheck.tenantSideViolations(jdbc)).isEmpty();
            su.execute("GRANT USAGE ON SCHEMA identity TO nabd_app");
            su.execute("GRANT SELECT ON identity.idc032_bad TO nabd_app");
            assertThat(IdentityRoleSelfCheck.tenantSideViolations(jdbc)).anyMatch(v -> v.contains("privilege on schema identity"))
                    .anyMatch(v -> v.contains("idc032_bad"));
            assertThatThrownBy(() -> new IdentityRoleSelfCheck(jdbc, new DefaultListableBeanFactory().getBeanProvider(IdentityDb.class)).run(null))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("refusing to start").hasMessageContaining("idc032_bad");
        } finally {
            su.execute("REVOKE ALL ON identity.idc032_bad FROM nabd_app");
            su.execute("REVOKE ALL ON SCHEMA identity FROM nabd_app");
            owner.execute("DROP TABLE identity.idc032_bad");
        }
        // clean again: the runner passes
        new IdentityRoleSelfCheck(jdbc, new DefaultListableBeanFactory().getBeanProvider(IdentityDb.class)).run(null);
    }

    @Test
    void theIdentitySideCheckFlagsAnOwnerAndATenantReach() {
        owner.execute("CREATE TABLE identity.idc032_own (id uuid PRIMARY KEY)");
        try {
            // run as the owner: it owns a table (the runtime role must not), and has no tenant reach
            assertThat(IdentityRoleSelfCheck.identitySideViolations(owner)).anyMatch(v -> v.contains("owns tables") && v.contains("idc032_own"));
            su.execute("GRANT SELECT ON tenants TO nabd_identity");
            try {
                assertThat(IdentityRoleSelfCheck.identitySideViolations(runtime)).anyMatch(v -> v.contains("reach tenant-plane tables") && v.contains("public.tenants"));
            } finally {
                su.execute("REVOKE SELECT ON tenants FROM nabd_identity");
            }
        } finally {
            owner.execute("DROP TABLE identity.idc032_own");
        }
    }

    @Test
    void noPasswordLiteralInTheBootstrapOrMigration() throws Exception {
        for (String f : new String[] {"../infra/db/bootstrap-identity-roles.sql", "../db/identity/migrations/V1__schema_and_roles.sql"}) {
            assertThat(Files.readString(Path.of(f))).as(f).doesNotContainPattern("(?i)password\\s+'");
        }
    }
}
