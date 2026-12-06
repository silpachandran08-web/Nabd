package com.nabd.hms.platform.provisioning;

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

    DemoSeedRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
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
        List<UUID> ids = new java.util.ArrayList<>();
        for (int n = 1; n <= DOCTORS; n++) {
            UUID id = com.nabd.hms.shared.UuidV7.next();
            jdbc.update("INSERT INTO staff (id, tenant_id, role_id, email, name, status, is_clinician) VALUES (?,?,?,?,?,'active',true)",
                    id, tenantId, roleId, "demo-doctor-" + n + DOCTOR_EMAIL_DOMAIN, "Demo Doctor " + n + " (" + specialtyLabel + ")");
            ids.add(id);
        }
        return ids;
    }

    /** Phones are "+" country code, a 9, then the patient number, padded to the country's usual length: a sequence, not a subscriber. */
    void insertPatients(UUID tenantId, String phonePrefix, int nsnLength) {
        jdbc.update("INSERT INTO patients (id, tenant_id, name, phone, dob, gender, is_synthetic) " +
                        "SELECT uuid_v7(), ?, 'Demo Patient ' || lpad(g::text, 3, '0'), ? || lpad(g::text, ?, '0'), DATE '1990-01-01' + (g * 97), " +
                        "(ARRAY['female','male'])[1 + g % 2], true FROM generate_series(1, ?) g",
                tenantId, phonePrefix, nsnLength - 1, PATIENTS);
    }

    /** Today's queue: the first patients, spread over the doctors, tokens numbered per doctor from 1. */
    int insertQueue(UUID tenantId, List<UUID> doctors, java.time.LocalDate day) {
        List<UUID> patients = jdbc.query("SELECT id FROM patients WHERE tenant_id = ? AND is_synthetic ORDER BY name LIMIT ?",
                (rs, i) -> rs.getObject(1, UUID.class), tenantId, QUEUE_STATUSES.size() * 2);
        UUID department = jdbc.query("SELECT id FROM departments WHERE tenant_id = ? ORDER BY created_at LIMIT 1",
                (rs, i) -> rs.getObject(1, UUID.class), tenantId).stream().findFirst().orElse(null);
        int[] token = new int[doctors.size()];
        for (int i = 0; i < patients.size(); i++) {
            int d = i % doctors.size();
            jdbc.update("INSERT INTO queue_entries (id, tenant_id, patient_id, doctor_id, department_id, queue_date, token_number, source, status) " +
                            "VALUES (?,?,?,?,?,?,?,'walk_in',?)",
                    com.nabd.hms.shared.UuidV7.next(), tenantId, patients.get(i), doctors.get(d), department, day, ++token[d], QUEUE_STATUSES.get(i % QUEUE_STATUSES.size()));
        }
        return patients.size();
    }

    /** Saga rollback: the queue rows, the demo patients (nothing else references them), then the doctors. */
    void delete(UUID tenantId) {
        jdbc.update("DELETE FROM queue_entries WHERE tenant_id = ? AND patient_id IN (SELECT id FROM patients WHERE tenant_id = ? AND is_synthetic)", tenantId, tenantId);
        jdbc.update("DELETE FROM patients WHERE tenant_id = ? AND is_synthetic", tenantId);
        jdbc.update("DELETE FROM staff WHERE tenant_id = ? AND email LIKE ?", tenantId, "%" + DOCTOR_EMAIL_DOMAIN);
    }
}
