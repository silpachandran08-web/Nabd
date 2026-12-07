package com.nabd.hms.patient.internal.privacy;

import com.nabd.hms.organization.api.ComplianceLightProvider.Light;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** ADM-033: the retention light shows the market default and says it cannot be shortened (no Docker). */
class Adm033RetentionLightTest {

    @Test
    void theMarketDefaultIsGreenAndExplainsItCannotBeShortened() {
        Light l = RetentionLight.rule("IN", 7);
        assertThat(l.status()).isEqualTo("green");
        assertThat(l.summary()).contains("Market default for IN").contains("7 kinds of record").contains("cannot be shortened");
    }

    @Test
    void aMarketWithoutAnyPeriodIsAmber() {
        assertThat(RetentionLight.rule("QA", 0).status()).isEqualTo("amber");
    }
}
