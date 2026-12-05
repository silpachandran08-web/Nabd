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
        return List.of(Table.of("specialty_observations").retain("clinical"),
                Table.of("specialty_patient_attributes").retain("clinical"),
                Table.of("specialty_patient_attribute_events").retain("clinical"),
                Table.of("procedure_sessions").retain("clinical"), // CLN-048
                Table.of("child_vaccine_doses").retain("clinical"), // CLN-052
                Table.of("audiograms").retain("clinical"), Table.of("visit_media").retain("clinical")); // CLN-054
    }
}
