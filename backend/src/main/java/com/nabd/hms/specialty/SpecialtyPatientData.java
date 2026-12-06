package com.nabd.hms.specialty;

import com.nabd.hms.shared.PatientDataExporter;
import org.springframework.stereotype.Component;

import java.util.List;

/** PLT-047: what the specialty module hands over in a patient's data export (CLN-044 observations and patient attributes). */
@Component
class SpecialtyPatientData implements PatientDataExporter {

    @Override
    public String module() {
        return "specialty";
    }

    @Override
    public List<Table> tables() {
        Table episodes = Table.of("pregnancy_episodes").retain("clinical"); // CLN-056
        Table blocks = Table.of("panchakarma_blocks").retain("clinical");
        return List.of(Table.of("specialty_observations").retain("clinical"),
                Table.of("specialty_patient_attributes").retain("clinical"),
                Table.of("specialty_patient_attribute_events").retain("clinical"),
                Table.of("procedure_sessions").retain("clinical"), // CLN-048
                Table.of("child_vaccine_doses").retain("clinical"), // CLN-052
                Table.of("growth_watch").retain("clinical"), Table.of("milestone_records").retain("clinical"), // W17 CI: declared by no module
                Table.of("immobilisations").retain("clinical"),
                Table.of("body_map_marks").retain("clinical"), Table.of("patch_tests").retain("clinical"), Table.of("photo_followups").retain("clinical"), // CLN-049 (W20: declared by no module)
                Table.of("audiograms").retain("clinical"), Table.of("visit_media").retain("clinical"), // CLN-054
                blocks, Table.child("panchakarma_days", "block_id", blocks).retain("clinical"), // CLN-057
                episodes, Table.child("anc_schedule_items", "episode_id", episodes).retain("clinical"));
    }
}
