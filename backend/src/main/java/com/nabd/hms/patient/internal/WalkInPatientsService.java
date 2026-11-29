package com.nabd.hms.patient.internal;

import com.nabd.hms.patient.PatientService;
import com.nabd.hms.patient.api.WalkInPatients;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

/** PHL-057: patient.api.WalkInPatients over PatientService, so the walk-in follows the same gates as the registration desk. */
@Service
@Transactional(propagation = Propagation.MANDATORY)
class WalkInPatientsService implements WalkInPatients {

    private final PatientService patients;

    WalkInPatientsService(PatientService patients) {
        this.patients = patients;
    }

    @Override
    public List<Match> findByPhone(UUID tenantId, String phone) {
        return patients.walkInMatches(tenantId, phone).stream().map(m -> new Match(m.id(), m.name(), m.mrn(), m.gender(), m.ageYears())).toList();
    }

    @Override
    public UUID register(UUID tenantId, UUID staffId, String name, String phone, int ageYears, String gender, boolean confirmedNotDuplicate) {
        return patients.registerWalkIn(tenantId, staffId, name, phone, ageYears, gender, confirmedNotDuplicate);
    }
}
