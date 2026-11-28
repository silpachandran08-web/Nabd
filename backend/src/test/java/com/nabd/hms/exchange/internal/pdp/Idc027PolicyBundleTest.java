package com.nabd.hms.exchange.internal.pdp;

import com.cedarpolicy.AuthorizationEngine;
import com.nabd.hms.exchange.api.ClinicalReadPolicy;
import com.nabd.hms.exchange.api.ClinicalReadPolicy.Action;
import com.nabd.hms.exchange.api.ClinicalReadPolicy.Decision;
import com.nabd.hms.exchange.api.ClinicalReadPolicy.Facts;
import org.junit.jupiter.api.Test;
import org.springframework.boot.actuate.info.Info;

import java.lang.reflect.Proxy;
import java.util.UUID;
import java.util.function.UnaryOperator;

import static org.assertj.core.api.Assertions.assertThat;

/** IDC-027: the platform bundle validates against its schema, and every floor and scope policy decides as documented. No Docker. */
class Idc027PolicyBundleTest {

    private final CedarClinicalReadPolicy pdp = new CedarClinicalReadPolicy();

    /** A verified doctor reading an existing patient in a clinic with no consent restriction. */
    private static Facts base() {
        return new Facts(UUID.randomUUID(), "doctor", "all_patients", true, false, UUID.randomUUID(), true,
                false, false, false, false, false);
    }

    private Decision read(Action a, UnaryOperator<Facts> change) {
        return pdp.decide(a, change.apply(base()));
    }

    private static Facts with(Facts f, String role, String scope, boolean verified, boolean bg, boolean exists, boolean defaultDeny,
                              boolean granted, boolean emergency, boolean withdrawn, boolean treated) {
        return new Facts(f.staffId(), role, scope, verified, bg, f.patientId(), exists, defaultDeny, granted, emergency, withdrawn, treated);
    }

    @Test
    void bundleValidatesAndCarriesAVersionThatChangesWithTheText() {
        // loading validated schema + policies (the constructor throws otherwise); version is VERSION + hash of the text
        assertThat(pdp.bundleVersion()).matches("\\d+\\+[0-9a-f]{12}");
        Info.Builder b = new Info.Builder();
        pdp.contribute(b);
        assertThat(b.build().getDetails()).containsKey("policyBundle");
        assertThat(base()).isNotNull();
        var d = read(Action.READ_PATIENT, f -> f);
        assertThat(d.permit()).isTrue();
        assertThat(d.policyIds()).containsExactly("permit-clinical-read");
        assertThat(d.bundleVersion()).isEqualTo(pdp.bundleVersion());
    }

    @Test
    void floorsDenyAndNameTheirPolicy() {
        assertDenied(read(Action.READ_PATIENT, f -> with(f, "doctor", "all_patients", false, false, true, false, false, false, false, false)),
                "floor-staff-unverified");
        assertDenied(read(Action.READ_PATIENT, f -> with(f, "doctor", "all_patients", true, false, false, false, false, false, false, false)),
                "floor-patient-missing");
        // default-deny clinic: a grant or an emergency basis opens it, nothing else does (break-glass included)
        assertDenied(read(Action.READ_PATIENT, f -> with(f, "doctor", "all_patients", true, true, true, true, false, false, false, false)),
                "floor-consent-default-deny");
        assertThat(read(Action.READ_PATIENT, f -> with(f, "doctor", "all_patients", true, false, true, true, true, false, false, false)).permit()).isTrue();
        assertThat(read(Action.READ_PATIENT, f -> with(f, "doctor", "all_patients", true, false, true, true, false, true, false, false)).permit()).isTrue();
        // legacy clinic: only a withdrawal blocks, and break-glass does not lift it
        assertDenied(read(Action.READ_PATIENT, f -> with(f, "doctor", "all_patients", true, true, true, false, false, false, true, false)),
                "floor-consent-withdrawn");
    }

    @Test
    void ownPatientsScopeIsLiftedByBreakGlassOnly() {
        assertDenied(read(Action.READ_PATIENT, f -> with(f, "doctor", "own_patients_only", true, false, true, false, false, false, false, false)),
                "scope-own-patients");
        assertThat(read(Action.READ_PATIENT, f -> with(f, "doctor", "own_patients_only", true, false, true, false, false, false, false, true)).permit()).isTrue();
        assertThat(read(Action.READ_PATIENT, f -> with(f, "doctor", "own_patients_only", true, true, true, false, false, false, false, false)).permit()).isTrue();
    }

    @Test
    void billingAndReceptionRolesAreAlwaysDeniedClinicalNotes() {
        for (String role : new String[]{"billing", "receptionist", "frontdesk_vitals"}) {
            // whatever else is true (all patients, verified, consent fine, even break-glass), the platform floor decides
            assertDenied(read(Action.READ_NOTE, f -> with(f, role, "all_patients", true, true, true, false, false, false, false, true)),
                    "floor-role-no-clinical-notes");
        }
        for (String role : new String[]{"doctor", "owner_doctor", "nurse", "owner", "custom"}) {
            assertThat(read(Action.READ_NOTE, f -> with(f, role, "all_patients", true, false, true, false, false, false, false, false)).permit())
                    .as(role).isTrue();
        }
        // the floor is about the note; the same role is not denied by it on another clinical read
        assertThat(read(Action.READ_PATIENT, f -> with(f, "billing", "all_patients", true, false, true, false, false, false, false, false)).permit()).isTrue();
    }

    @Test
    void anEngineErrorIsADenyNotAPermit() {
        AuthorizationEngine real = PolicyBundle.engine();
        AuthorizationEngine broken = (AuthorizationEngine) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{AuthorizationEngine.class},
                (p, m, a) -> {
                    if (m.getName().equals("isAuthorized")) throw new com.cedarpolicy.model.exception.AuthException("boom");
                    try {
                        return m.invoke(real, a);
                    } catch (java.lang.reflect.InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
        var failing = new CedarClinicalReadPolicy(broken, PolicyBundle.load(real, "policies"));
        Decision d = failing.decide(Action.READ_PATIENT, base());
        assertThat(d.permit()).isFalse();
        assertThat(d.error()).isTrue();
        assertThat(d.policyIds()).containsExactly(ClinicalReadPolicy.ERROR_ID);
    }

    @Test
    void aBundleThatDoesNotValidateRefusesToLoad() {
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class, () -> PolicyBundle.load(PolicyBundle.engine(), "policies-missing"));
    }

    private static void assertDenied(Decision d, String policyId) {
        assertThat(d.permit()).isFalse();
        assertThat(d.policyIds()).contains(policyId);
    }
}
