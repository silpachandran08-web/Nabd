package com.nabd.hms.platform.tenant;

import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Wave 1 QA-A cases D1-D3 (V4170 grants). */
class W1QaAGrantsApiTest extends ApiTestBase {

    boolean priv(JdbcTemplate su, String role, String table, String priv) {
        return su.queryForObject("SELECT has_table_privilege(?, ?, ?)", Boolean.class, role, table, priv);
    }

    @Test
    void d1_appRoleHasNoWriteOnFlywayLedger() {
        JdbcTemplate su = new JdbcTemplate(superuserDataSource());
        for (String p : List.of("INSERT", "UPDATE", "DELETE", "TRUNCATE", "REFERENCES", "TRIGGER")) {
            assertThat(priv(su, APP_ROLE, "public.flyway_schema_history", p)).as(p).isFalse();
        }
        assertThatThrownBy(() -> jdbc.update("INSERT INTO flyway_schema_history (installed_rank, version, description, type, script, checksum, installed_by, execution_time, success) VALUES (99999,'99999','x','SQL','x',1,'x',0,true)"))
                .isInstanceOf(DataAccessException.class).rootCause().hasMessageContaining("permission denied");
        assertThat(su.queryForObject("SELECT count(*) FROM flyway_schema_history WHERE installed_rank = 99999", Integer.class)).isZero();
        // the app role still works on a normal table (the revoke is not blanket)
        assertThat(priv(su, APP_ROLE, "public.patients", "INSERT")).isTrue();
    }

    @Test
    void d2_reportsRoleOwnersColumns() {
        JdbcTemplate su = new JdbcTemplate(superuserDataSource());
        assertThat(su.queryForObject("SELECT has_column_privilege(?, 'public.owners', 'pin_hash', 'SELECT')", Boolean.class, REPORTS_ROLE)).isFalse();
        List<String> cols = su.queryForList("SELECT attname FROM pg_attribute WHERE attrelid='public.owners'::regclass AND attnum>0 AND NOT attisdropped AND attname NOT IN ('pin_hash','mfa_secret_enc','mfa_pending_secret_enc','invite_token_hash','pin_reset_token_hash','whatsapp_otp_hash')", String.class);
        assertThat(cols).isNotEmpty();
        for (String c : cols) {
            assertThat(su.queryForObject("SELECT has_column_privilege(?, 'public.owners', ?, 'SELECT')", Boolean.class, REPORTS_ROLE, c)).as(c).isTrue();
        }
        for (String p : List.of("INSERT", "UPDATE", "DELETE", "TRUNCATE")) {
            assertThat(priv(su, REPORTS_ROLE, "public.owners", p)).as(p).isFalse();
            assertThat(priv(su, REPORTS_ROLE, "public.patients", p)).as("patients " + p).isFalse();
        }
        // a role that inherits from PUBLIC must not get pin_hash back
        assertThat(su.queryForObject("SELECT has_column_privilege('public', 'public.owners', 'pin_hash', 'SELECT')", Boolean.class)).isFalse();
        // columns added to owners AFTER V4170 would not be readable by reports: report the current set mismatch as zero
        JdbcTemplate reports = new JdbcTemplate(dataSourceFor(REPORTS_ROLE, REPORTS_ROLE_PW));
        assertThatThrownBy(() -> reports.queryForList("SELECT o.* FROM owners o")).isInstanceOf(DataAccessException.class);
    }

    @Test
    void d3_exploratory_credentialColumnsReadableByReports() {
        JdbcTemplate su = new JdbcTemplate(superuserDataSource());
        List<String> hits = su.queryForList("""
                SELECT c.table_schema || '.' || c.table_name || '.' || c.column_name FROM information_schema.columns c
                JOIN pg_class k ON k.relname = c.table_name JOIN pg_namespace n ON n.oid = k.relnamespace AND n.nspname = c.table_schema
                WHERE c.table_schema IN ('public','master') AND k.relkind IN ('r','p')
                  AND c.column_name ~* '(hash|secret|token|pin|password|mfa|otp|_enc$|api_key)'
                  AND has_column_privilege('nabd_reports', k.oid, c.column_name, 'SELECT')
                ORDER BY 1""", String.class);
        System.out.println("W1QAA D3 credential-like columns readable by nabd_reports: " + hits);
        assertThat(hits.stream().filter(h -> h.matches(".*\\.(pin_hash|password_hash|mfa_secret_enc|secret_hash|refresh_token.*)$")).toList()).isEmpty();
    }
}
