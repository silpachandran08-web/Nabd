package com.nabd.hms.messaging;

import com.nabd.hms.organization.api.ComplianceLightProvider.Light;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** ADM-033: the message-template light (no Docker). Red = one rejected; amber = none, paused or in review; green = all approved. */
class Adm033TemplatesLightTest {

    @Test
    void rejectedIsRedPausedAndInReviewAndNoneAreAmberAllApprovedIsGreen() {
        assertThat(TemplatesLight.rule(10, 0, 1, 0)).extracting(Light::status, Light::summary).containsExactly("red", "1 template(s) rejected by WhatsApp");
        assertThat(TemplatesLight.rule(10, 0, 1, 2).status()).as("rejected wins").isEqualTo("red");
        assertThat(TemplatesLight.rule(10, 0, 0, 2).status()).isEqualTo("amber");
        assertThat(TemplatesLight.rule(10, 3, 0, 0).status()).isEqualTo("amber");
        assertThat(TemplatesLight.rule(0, 0, 0, 0)).extracting(Light::status, Light::summary).containsExactly("amber", "No WhatsApp message templates yet");
        assertThat(TemplatesLight.rule(10, 0, 0, 0)).extracting(Light::status, Light::summary).containsExactly("green", "All 10 templates approved");
    }
}
