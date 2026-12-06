package com.nabd.hms.clinical;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** W17 QA-A, CLN-034 C34-18: whatever tiers are configured, a warning whose built-in rule needs a decision is never advisory. */
class S17QaCln034TierFloorTest {

    private static final List<String> KINDS = List.of("allergy", "pregnancy", "controlled", "ddi", "duplicate");
    private static final List<String> SEVERITIES = List.of("mild", "moderate", "severe", "caution", "contraindicated", "major", "minor");
    private static final List<String> TIERS = List.of("interruptive", "required_decision", "advisory");

    @Test
    void noConfigurationMakesAGateAdvisory() {
        for (String k : KINDS) for (String s : SEVERITIES) for (String t : TIERS) for (int version : new int[]{0, 1, 7}) {
            AlertTierService.Tiers tiers = new AlertTierService.Tiers(version, Map.of(k + ":" + s, t));
            assertThat(tiers.tier(k, s, true)).as("%s:%s configured %s v%d", k, s, t, version).isNotEqualTo("advisory");
        }
    }

    @Test
    void unknownPairAndBaselineKeepTheBuiltInGate() {
        assertThat(AlertTierService.Tiers.BASELINE.tier("ddi", "major", true)).isEqualTo("required_decision");
        assertThat(AlertTierService.Tiers.BASELINE.tier("ddi", "minor", false)).isEqualTo("advisory");
        assertThat(new AlertTierService.Tiers(3, Map.of()).tier("allergy", "severe", true)).isEqualTo("interruptive");
    }

    @Test
    void shippedDefaultsNeverAdvisoryWhereTheCodeRequiresADecision() {
        // pairs the Java rules gate on: ddi/duplicate contraindicated+major, allergy severe, every pregnancy and controlled row
        for (String p : List.of("ddi:contraindicated", "ddi:major", "duplicate:contraindicated", "duplicate:major", "allergy:severe", "pregnancy:severe", "pregnancy:caution", "controlled:caution")) {
            assertThat(AlertTierService.V1_DEFAULTS.get(p)).as(p).isNotEqualTo("advisory").isNotNull();
        }
        assertThat(RxInteractionRules.requiresDecision("major")).isTrue();
        assertThat(RxInteractionRules.requiresDecision("contraindicated")).isTrue();
        assertThat(RxInteractionRules.requiresDecision("moderate")).isFalse();
    }
}
