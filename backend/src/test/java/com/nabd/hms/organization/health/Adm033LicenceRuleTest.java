package com.nabd.hms.organization.health;

import com.nabd.hms.organization.api.ComplianceLightProvider.Light;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** ADM-033: the licences light (no Docker). Red = expired or expiring within 7 days; amber = within 30 days or none registered; green = all current. */
class Adm033LicenceRuleTest {

    @Test
    void oneLicenceExpiringWithinSevenDaysIsRedWithThePlainWordsAndALinkToTheRegister() {
        Light l = OrgLights.licences(3, 0, 1, 1);
        assertThat(l.status()).isEqualTo("red");
        assertThat(l.summary()).isEqualTo("1 expiring within 7 days");
        assertThat(l.fixUrl()).isEqualTo("/setup/licences");
    }

    @Test
    void thirtyDayAndExpiredAndEmptyAndCurrentCases() {
        assertThat(OrgLights.licences(2, 0, 0, 1)).extracting(Light::status, Light::summary).containsExactly("amber", "1 expiring within 30 days");
        assertThat(OrgLights.licences(2, 1, 0, 0)).extracting(Light::status, Light::summary).containsExactly("red", "1 expired");
        assertThat(OrgLights.licences(0, 0, 0, 0)).extracting(Light::status, Light::summary).containsExactly("amber", "No licences registered yet");
        assertThat(OrgLights.licences(4, 0, 0, 0)).extracting(Light::status, Light::summary).containsExactly("green", "All 4 licences are current");
        assertThat(OrgLights.licences(5, 1, 2, 3).summary()).isEqualTo("1 expired, 2 expiring within 7 days, 1 expiring within 30 days");
    }
}
