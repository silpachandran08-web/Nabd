package com.nabd.hms.lab;

import com.nabd.hms.shared.PatientDataExporter;
import org.springframework.stereotype.Component;

import java.util.List;

/** PLT-048-D1: the lab module's patient tables were declared by no module, so export and erasure skipped them. */
@Component
class LabPatientData implements PatientDataExporter {

    @Override
    public String module() {
        return "lab";
    }

    @Override
    public List<Table> tables() {
        return List.of(Table.of("lab_orders").retain("clinical"),
                Table.of("lab_results").retain("clinical"),
                Table.of("lab_reports").retain("clinical"),
                Table.of("lab_critical_alerts").retain("clinical"));
    }
}
