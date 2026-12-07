package com.nabd.hms.platform.incident;

import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * PLT-051: the notification templates a case may log. The wording of the regulator forms lives in the runbooks
 * (docs/security/runbooks); only the clinic owner email is composed here, and it carries no patient data. Bumping a version
 * here is what a changed template looks like in the notification log.
 */
final class IncidentTemplates {

    record Template(String id, int version, String recipientType, Set<String> channels, String clock) {
    }

    private static final Map<String, Template> ALL = Map.of(
            "cert_in_report", new Template("cert_in_report", 1, "regulator", Set.of("regulator_form", "email"), IncidentClocks.KEY_CERT_IN),
            "dpdp_board_notice", new Template("dpdp_board_notice", 1, "regulator", Set.of("regulator_form", "email"), IncidentClocks.KEY_DPDP),
            "clinic_owner_incident_notice", new Template("clinic_owner_incident_notice", 1, "tenant", Set.of("email"), null),
            "patient_incident_notice", new Template("patient_incident_notice", 1, "patient", Set.of("whatsapp", "email", "letter"), null));

    private IncidentTemplates() {
    }

    static Optional<Template> find(String id) {
        return Optional.ofNullable(ALL.get(id));
    }
}
