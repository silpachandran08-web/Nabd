package com.nabd.hms.patient.notice;

import com.nabd.hms.organization.api.ComplianceLightProvider.Light;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** ADM-033: consent coverage thresholds (no Docker): >= 95 green, 80 to under 95 amber, under 80 red; coverage = patients on the CURRENT notice version. */
class Adm033ConsentLightTest {

    @Test
    void ninetyEightPercentOnTheCurrentNoticeIsGreen() {
        Light l = ConsentCoverageLight.rule(100, 98, 0);
        assertThat(l.status()).isEqualTo("green");
        assertThat(l.summary()).startsWith("98.0%");
    }

    @Test
    void boundariesAreInclusiveOnTheLowerSideOfEachBand() {
        assertThat(ConsentCoverageLight.rule(100, 95, 0).status()).isEqualTo("green");
        assertThat(ConsentCoverageLight.rule(1000, 949, 0).status()).isEqualTo("amber");
        assertThat(ConsentCoverageLight.rule(100, 80, 0).status()).isEqualTo("amber");
        assertThat(ConsentCoverageLight.rule(1000, 799, 0).status()).isEqualTo("red");
    }

    @Test
    void anOlderNoticeVersionDoesNotCountAsCoveredAndNoPatientsMeansNothingIsUncovered() {
        assertThat(ConsentCoverageLight.rule(100, 98, 10).status()).as("88% are on the current version").isEqualTo("amber");
        assertThat(ConsentCoverageLight.rule(100, 10, 50).status()).isEqualTo("red");
        assertThat(ConsentCoverageLight.rule(0, 0, 0).status()).isEqualTo("green");
    }
}
