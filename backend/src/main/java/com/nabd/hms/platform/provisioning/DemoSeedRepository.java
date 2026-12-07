package com.nabd.hms.platform.provisioning;

import com.nabd.hms.iam.api.DemoDoctors;
import com.nabd.hms.organization.api.OrganizationConfig;
import com.nabd.hms.patient.api.SyntheticPatients;
import com.nabd.hms.queue.api.VisitCommands;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.UUID;

/**
 * ADM-003 seed_demo: the synthetic demo clinic of a trial tenant, written inside the provisioning step's transaction (the step has
 * already bound the new tenant, so RLS applies). Everything is invented sample data: no clinical text, no real person; patients
 * carry is_synthetic = true so ADM-004's purge removes them. Doctors have no sign-in and no registration number.
 */
@Repository
class DemoSeedRepository {

    static final int PATIENTS = 120;
    static final int DOCTORS = 3;
    static final String DOCTOR_EMAIL_DOMAIN = "@demo.invalid";
    /** Demo patients put in today's queue, round-robin over the doctors, with the states a live morning shows. */
    private static final List<String> QUEUE_STATUSES = List.of("completed", "completed", "in_consult", "vitals_pending", "waiting", "waiting", "waiting", "checked_in", "checked_in");

    private final JdbcTemplate jdbc;
    private final DemoDoctors doctors;
    private final SyntheticPatients patients;
    private final VisitCommands visits;
    private final OrganizationConfig organization;

    DemoSeedRepository(JdbcTemplate jdbc, DemoDoctors doctors, SyntheticPatients patients, VisitCommands visits, OrganizationConfig organization) {
        this.jdbc = jdbc;
        this.doctors = doctors;
        this.patients = patients;
        this.visits = visits;
        this.organization = organization;
    }

    boolean seeded(UUID tenantId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM staff WHERE tenant_id = ? AND email LIKE ?)", Boolean.class,
                tenantId, "%" + DOCTOR_EMAIL_DOMAIN));
    }

    /** @return the Doctor preset role, or empty when the tenant's presets do not include one. */
    UUID doctorRole(UUID tenantId) {
        return jdbc.query("SELECT id FROM roles WHERE tenant_id = ? AND preset_code = 'doctor' LIMIT 1", (rs, i) -> rs.getObject(1, UUID.class), tenantId)
                .stream().findFirst().orElseThrow(() -> new IllegalStateException("seed_demo ran before seed_masters created the Doctor role"));
    }

    List<UUID> insertDoctors(UUID tenantId, UUID roleId, String specialtyLabel) {
        return doctors.insert(tenantId, roleId, specialtyLabel, DOCTORS, DOCTOR_EMAIL_DOMAIN);
    }

    /** Phones are "+" country code, a 9, then the patient number, padded to the country's usual length: a sequence, not a subscriber. */
    void insertPatients(String phonePrefix, int nsnLength) {
        patients.seed(phonePrefix, nsnLength, PATIENTS);
    }

    /** Today's queue: the first patients, spread over the doctors, tokens numbered per doctor from 1. */
    int insertQueue(UUID tenantId, List<UUID> doctorIds, java.time.LocalDate day) {
        List<UUID> ids = patients.ids(QUEUE_STATUSES.size() * 2);
        UUID department = organization.firstDepartment(tenantId).orElse(null);
        return visits.seedDemoQueue(tenantId, ids, doctorIds, department, day, QUEUE_STATUSES);
    }

    /** Saga rollback: the demo patients with their queue rows (purgeBatch removes dependants first), then the doctors. */
    void delete(UUID tenantId) {
        while (patients.purgeBatch(500).patients() > 0) {
            // loop until none are left
        }
        doctors.deleteDemo(tenantId, DOCTOR_EMAIL_DOMAIN);
    }
}
