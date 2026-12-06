package com.nabd.hms.patient.privacy;

import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** PLT-055: the AE medical-record schedule is 25 years, cannot be lowered, is never executed unconfirmed, and IN is unchanged. */
class Plt055RetentionAeTest extends ApiTestBase {

    private final JdbcTemplate su = new JdbcTemplate(superuserDataSource());

    private String q(String market, String cls, String col) {
        return su.queryForObject("SELECT " + col + " FROM retention_policies WHERE market = ? AND data_class = ?", String.class, market, cls);
    }

    @Test
    void aeClinicalRowsAre25YearsFloorAndUnconfirmed() {
        for (String cls : new String[] {"clinical_opd", "clinical_inpatient"}) {
            assertThat(su.queryForObject("SELECT retention_period = interval '25 years' AND floor_period = interval '25 years' "
                    + "AND needs_legal_check AND confirmed_at IS NULL FROM retention_policies WHERE market = 'AE' AND data_class = ?", Boolean.class, cls)).isTrue();
        }
    }

    @Test
    void aeRetentionCannotBeLowered() {
        assertThatThrownBy(() -> su.update("UPDATE retention_policies SET retention_period = interval '10 years' WHERE market = 'AE' AND data_class = 'clinical_opd'"))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void indiaIsUnchanged() {
        assertThat(q("IN", "clinical_opd", "retention_period::text")).isEqualTo("3 years");
        assertThat(q("IN", "clinical_inpatient", "retention_period::text")).isNull();
        assertThat(q("AE", "messages", "retention_period::text")).isNull();
    }
}
