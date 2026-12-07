package com.nabd.hms.identity.internal;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * IDC-032: boot self-check for the plane split. ON with app.identity.self-check.enabled=true (the prod-config CI job and production).
 * Core refuses to start, naming the offenders, when its tenant role holds any privilege on identity.*, when an identity table lacks
 * enabled+forced RLS, or (once the identity pool is configured) when the identity role owns a table, bypasses RLS or reaches the tenant plane.
 */
@Component
@ConditionalOnProperty(name = "app.identity.self-check.enabled", havingValue = "true")
public class IdentityRoleSelfCheck implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(IdentityRoleSelfCheck.class);
    /** Flyway's own history table is the owner's bookkeeping, not data; the runtime role has no grant on it. */
    private static final String HISTORY = "flyway_schema_history";
    private static final String TENANT_ROLES = "'nabd_app','nabd_reports','nabd_migrator','nabd_definer','nabd_platform','nabd_control'";

    private final JdbcTemplate app;
    private final ObjectProvider<IdentityDb> identity;

    public IdentityRoleSelfCheck(JdbcTemplate app, ObjectProvider<IdentityDb> identity) {
        this.app = app;
        this.identity = identity;
    }

    @Override
    public void run(ApplicationArguments args) {
        IdentityDb db = identity.getIfAvailable();
        List<String> problems = db == null ? tenantSideViolations(app) : concat(tenantSideViolations(app), identitySideViolations(db.jdbc()));
        if (!problems.isEmpty()) {
            throw new IllegalStateException("identity role self-check failed, refusing to start: " + String.join("; ", problems));
        }
        log.info("identity role self-check passed: the tenant role has no access to identity.*, every identity table forces RLS");
    }

    /** Run as the tenant app role. Package-visible so a test can run it as a role of its choice. */
    static List<String> tenantSideViolations(JdbcTemplate jdbc) {
        List<String> out = new ArrayList<>();
        if (!exists(jdbc)) {
            return out;
        }
        if (Boolean.TRUE.equals(jdbc.queryForObject("SELECT has_schema_privilege(current_user, 'identity', 'USAGE,CREATE')", Boolean.class))) {
            out.add("the tenant role has a privilege on schema identity");
        }
        List<String> objs = jdbc.queryForList(
                "SELECT c.relname FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace WHERE n.nspname = 'identity' "
                        + "AND c.relkind IN ('r','p','v','m','f') AND has_table_privilege(current_user, c.oid, 'SELECT,INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER') ORDER BY 1", String.class);
        if (!objs.isEmpty()) {
            out.add("the tenant role holds privileges on identity tables " + objs);
        }
        List<String> fns = jdbc.queryForList("SELECT p.oid::regprocedure::text FROM pg_proc p JOIN pg_namespace n ON n.oid = p.pronamespace "
                + "WHERE n.nspname = 'identity' AND has_function_privilege(current_user, p.oid, 'EXECUTE') ORDER BY 1", String.class);
        if (!fns.isEmpty()) {
            out.add("the tenant role may execute identity functions " + fns);
        }
        List<String> roles = jdbc.queryForList("SELECT rolname FROM pg_roles WHERE rolname IN ('nabd_identity','nabd_identity_owner') "
                + "AND pg_has_role(current_user, oid, 'MEMBER') ORDER BY 1", String.class);
        if (!roles.isEmpty()) {
            out.add("the tenant role is a member of " + roles);
        }
        List<String> noRls = jdbc.queryForList("SELECT c.relname FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace WHERE n.nspname = 'identity' "
                + "AND c.relkind IN ('r','p') AND c.relname <> '" + HISTORY + "' AND NOT (c.relrowsecurity AND c.relforcerowsecurity) ORDER BY 1", String.class);
        if (!noRls.isEmpty()) {
            out.add("identity tables without enabled+forced RLS " + noRls);
        }
        return out;
    }

    /** Run as the identity runtime role. */
    static List<String> identitySideViolations(JdbcTemplate jdbc) {
        List<String> out = new ArrayList<>();
        if (Boolean.TRUE.equals(jdbc.queryForObject("SELECT rolsuper OR rolbypassrls FROM pg_roles WHERE rolname = current_user", Boolean.class))) {
            out.add("the identity role is superuser or BYPASSRLS");
        }
        List<String> owned = jdbc.queryForList("SELECT n.nspname || '.' || c.relname FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace "
                + "WHERE n.nspname = 'identity' AND c.relkind IN ('r','p') AND pg_has_role(current_user, c.relowner, 'MEMBER') ORDER BY 1", String.class);
        if (!owned.isEmpty()) {
            out.add("the identity runtime role owns tables " + owned);
        }
        List<String> tenant = jdbc.queryForList("SELECT n.nspname || '.' || c.relname FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace "
                + "WHERE n.nspname NOT IN ('identity','pg_catalog','information_schema','pg_toast') AND c.relkind IN ('r','p','v','m') "
                + "AND has_table_privilege(current_user, c.oid, 'SELECT,INSERT,UPDATE,DELETE,TRUNCATE') ORDER BY 1 LIMIT 20", String.class);
        if (!tenant.isEmpty()) {
            out.add("the identity role can reach tenant-plane tables " + tenant);
        }
        List<String> definers = jdbc.queryForList("SELECT p.oid::regprocedure::text FROM pg_proc p JOIN pg_namespace n ON n.oid = p.pronamespace "
                + "WHERE n.nspname NOT IN ('identity','pg_catalog','information_schema') AND p.prosecdef "
                + "AND NOT EXISTS (SELECT 1 FROM pg_depend d WHERE d.classid = 'pg_proc'::regclass AND d.objid = p.oid AND d.deptype = 'e') "
                + "AND has_function_privilege(current_user, p.oid, 'EXECUTE') ORDER BY 1 LIMIT 20", String.class);
        if (!definers.isEmpty()) {
            out.add("identity role may execute tenant-plane definer functions " + definers);
        }
        List<String> roles = jdbc.queryForList("SELECT rolname FROM pg_roles WHERE rolname IN (" + TENANT_ROLES + ") "
                + "AND pg_has_role(current_user, oid, 'MEMBER') ORDER BY 1", String.class);
        if (!roles.isEmpty()) {
            out.add("the identity role is a member of tenant roles " + roles);
        }
        return out;
    }

    private static boolean exists(JdbcTemplate jdbc) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM pg_namespace WHERE nspname = 'identity')", Boolean.class));
    }

    private static List<String> concat(List<String> a, List<String> b) {
        List<String> r = new ArrayList<>(a);
        r.addAll(b);
        return r;
    }
}
